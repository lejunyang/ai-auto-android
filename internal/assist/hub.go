package assist

// 功能用途：管理查看者、编码协商和有界发送队列，隔离慢连接对抓屏和其他查看者的影响。

import (
	"context"
	"encoding/json"
	"io"
	"sync"

	"github.com/lejunyang/ai-auto-android/internal/adb"
)

const (
	outboxLimit  = 32
	videoBacklog = 8
)

type outbound struct {
	op    byte
	data  []byte
	media string
}

type viewer struct {
	conn       *wsConn
	wake       chan struct{}
	queue      []outbound
	mode       string
	awaitKey   bool
	needStream bool
	closed     bool
	touch      *touch
	wheel      *wheel
	// audioOn 表示该查看者点开了声音，只有它会收到 Opus 帧。
	audioOn bool
}

type hub struct {
	ctx    context.Context
	config Options
	client *adb.Client
	device deviceInfo
	screen adb.PrimaryDisplay
	source screenSource
	// motion 非空时虚拟屏触摸跟手转发，否则松手后合成手势。
	motion motionSink
	// unicode 非空时虚拟屏上的非 ASCII 文字经 App Bridge 在光标处插入。
	unicode TextBridge
	stderr  io.Writer
	logMu   sync.Mutex
	// audio 非空表示操作员用 --audio 开启了虚拟屏声音转发。
	audio audioOpener

	mu                              sync.Mutex
	viewers                         map[*viewer]bool
	holder                          *viewer
	codecs                          []string
	reserved                        int
	screenValid                     bool
	everJoined                      bool
	closing                         bool
	jpegWake, videoWake, keyRequest chan struct{}
	jpegCancel, videoCancel         context.CancelFunc
	lastJPEG                        []byte
	lastJPEGHash                    string
	stream                          message
	// audioState 是最近一次广播的声音状态，audioConfig 是当前流的 Opus 配置帧，新打开声音的查看者先收到它们。
	audioState  message
	audioConfig []byte
	audioWake   chan struct{}

	inputs           []queuedInput
	inputWake        chan struct{}
	workers, sockets sync.WaitGroup
}

func newHub(ctx context.Context, options Options, client *adb.Client, device deviceInfo, screen adb.PrimaryDisplay, stderr io.Writer) *hub {
	return &hub{
		ctx: ctx, config: options, client: client, device: device, screen: screen, stderr: stderr,
		source:  primarySource{client: client, serial: options.Serial},
		viewers: make(map[*viewer]bool), screenValid: true, codecs: append([]string(nil), options.codecs...),
		jpegWake: make(chan struct{}, 1), videoWake: make(chan struct{}, 1), keyRequest: make(chan struct{}, 1),
		inputWake: make(chan struct{}, 1), audioWake: make(chan struct{}, 1),
		audioState: message{"type": "audio", "state": "connecting"},
	}
}

func notify(wake chan struct{}) {
	select {
	case wake <- struct{}{}:
	default:
	}
}

func (h *hub) start() {
	h.workers.Go(h.runJPEG)
	h.workers.Go(h.runVideo)
	h.workers.Go(h.runInputs)
	h.workers.Go(h.runAudio)
}

func (h *hub) shutdown() {
	h.mu.Lock()
	h.closing = true
	for v := range h.viewers {
		v.stop()
	}
	h.mu.Unlock()
	h.sockets.Wait()
	h.workers.Wait()
}

func (v *viewer) stop() {
	v.retire()
	if v.conn != nil {
		_ = v.conn.Close()
	}
}

// retire 让发送协程退出但不关闭连接，供读取方继续完成关闭握手。
func (v *viewer) retire() {
	v.closed = true
	notify(v.wake)
}

func (v *viewer) enqueue(item outbound) {
	if v.closed {
		return
	}
	if len(v.queue) == outboxLimit {
		v.stop()
		return
	}
	v.queue = append(v.queue, item)
	notify(v.wake)
}

func (v *viewer) control(msg message) {
	data, _ := json.Marshal(msg)
	v.enqueue(outbound{op: wsText, data: data})
}

func (v *viewer) dropMedia(codec string) {
	kept := v.queue[:0]
	for _, item := range v.queue {
		if item.media == "" || (codec != "" && item.media != codec) {
			kept = append(kept, item)
		}
	}
	clear(v.queue[len(kept):])
	v.queue = kept
}

func (v *viewer) video(data []byte, key bool, stream message) {
	count := 0
	for _, item := range v.queue {
		if item.media == videoCodec {
			count++
		}
	}
	if count >= videoBacklog || len(v.queue) >= outboxLimit-1 {
		v.dropMedia(videoCodec)
		v.awaitKey, v.needStream = true, true
	}
	if v.awaitKey && !key {
		return
	}
	v.awaitKey = false
	if v.needStream {
		info, _ := json.Marshal(stream)
		v.enqueue(outbound{op: wsText, data: info, media: videoCodec})
		v.needStream = false
	}
	v.enqueue(outbound{op: wsBinary, data: data, media: videoCodec})
}

func (v *viewer) jpeg(data []byte) {
	v.dropMedia(jpegCodec)
	if data != nil && len(v.queue) < outboxLimit {
		v.enqueue(outbound{op: wsBinary, data: data, media: jpegCodec})
	}
}

func (h *hub) reserve() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing || h.ctx.Err() != nil || h.reserved >= h.config.MaxViewers {
		return false
	}
	h.reserved++
	h.sockets.Add(1)
	return true
}

func (h *hub) unreserve() {
	h.mu.Lock()
	h.reserved--
	h.mu.Unlock()
	h.sockets.Done()
}

func (h *hub) join(v *viewer) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.closing || h.ctx.Err() != nil {
		return false
	}
	v.mode = jpegCodec
	h.viewers[v] = true
	if !h.everJoined && !h.config.ViewOnly {
		h.holder = v
	}
	h.everJoined = true
	v.control(message{
		"type": "ready", "source": "android", "os": "android", "view_only": h.config.ViewOnly,
		"frames": message{"header": frameHeader, "codec": jpegCodec, "codecs": h.codecs},
		"mode":   message{"codec": jpegCodec}, "device": h.device,
	})
	h.controlChanged()
	v.jpeg(h.lastJPEG)
	h.updatePipelines()
	return true
}

// leave 立即收回查看者的控制权和媒体，连接由调用方关闭。
func (h *hub) leave(v *viewer) {
	h.mu.Lock()
	defer h.mu.Unlock()
	v.retire()
	h.clearInputs(v)
	delete(h.viewers, v)
	notify(h.audioWake)
	if h.holder == v {
		h.holder = nil
	}
	h.controlChanged()
	h.updatePipelines()
}

func (h *hub) controlChanged() {
	for v := range h.viewers {
		v.control(message{"type": "control", "you": h.holder == v, "holder": h.holder != nil, "viewers": len(h.viewers)})
	}
}

func (h *hub) changeHolder(v *viewer) {
	if h.holder != v {
		if h.holder != nil {
			h.clearInputs(h.holder)
		}
		h.holder = v
		h.controlChanged()
	}
}

func (h *hub) writeViewer(v *viewer) {
	for {
		h.mu.Lock()
		if v.closed {
			h.mu.Unlock()
			return
		}
		if len(v.queue) == 0 {
			h.mu.Unlock()
			<-v.wake
			continue
		}
		item := v.queue[0]
		v.queue[0] = outbound{}
		v.queue = v.queue[1:]
		h.mu.Unlock()
		if err := v.conn.writeFrame(item.op, item.data); err != nil {
			// 写失败时关闭连接，让阻塞在读取上的处理协程退出。
			_ = v.conn.Close()
			return
		}
	}
}

func (h *hub) hasMode(codec string) bool {
	if !h.screenValid {
		return false
	}
	for v := range h.viewers {
		if v.mode == codec && !v.closed {
			return true
		}
	}
	return false
}

func (h *hub) updatePipelines() {
	if !h.hasMode(jpegCodec) && h.jpegCancel != nil {
		h.jpegCancel()
	}
	if !h.hasMode(videoCodec) && h.videoCancel != nil {
		h.videoCancel()
	}
	notify(h.jpegWake)
	notify(h.videoWake)
}

func (h *hub) changeScreen(screen adb.PrimaryDisplay) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.screenValid && screen == h.screen {
		return
	}
	h.screen, h.screenValid = screen, true
	h.device.Width, h.device.Height, h.device.Rotation = screen.Width, screen.Height, screen.Rotation
	h.resetScreen()
	for v := range h.viewers {
		v.control(message{"type": "screen", "width": screen.Width, "height": screen.Height, "rotation": screen.Rotation})
	}
	h.updatePipelines()
}

func (h *hub) suspendScreen() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if !h.screenValid {
		return
	}
	h.screenValid = false
	h.resetScreen()
	for v := range h.viewers {
		v.fail("The " + h.source.name() + " is temporarily unavailable.")
	}
	h.updatePipelines()
}

// resetScreen 丢弃旧像素空间的缓存和未执行输入，避免把折叠前的动作发往新显示。
func (h *hub) resetScreen() {
	h.lastJPEG, h.lastJPEGHash, h.stream = nil, "", nil
	h.inputs = nil
	for v := range h.viewers {
		h.clearInputs(v)
		v.dropMedia("")
		v.awaitKey, v.needStream = true, true
	}
	if h.jpegCancel != nil {
		h.jpegCancel()
	}
	if h.videoCancel != nil {
		h.videoCancel()
	}
}
