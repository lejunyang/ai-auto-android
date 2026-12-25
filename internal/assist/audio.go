package assist

// 功能用途：转发 helper 采集的虚拟屏声音（Opus 包），只发给点开了声音的查看者，并管理采集的开启、重连与空闲断开。
//
// 只在操作员用 `--audio` 启动且 `--display N`（N>0）时存在；主屏声音从不采集。没有查看者打开声音时不连 helper，
// 最后一个打开声音的查看者离开或关掉声音 30 秒后断开采集，手机上的通知随之改为已停止。

import (
	"context"
	"errors"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

const (
	// opusCodec 是二进制帧头第 2 字节的编码号：1 为 JPEG，3 为 H.264，4 为 Opus。
	opusCodec    byte = 4
	audioMedia        = "opus"
	audioBacklog      = 16
)

// audioIdleClose 是没人听之后保持采集的时长；测试里调短。
var audioIdleClose = 30 * time.Second

// audioStream 是一路声音流的读取面，便于测试替身。
type audioStream interface {
	Next() (vdisplay.AudioPacket, error)
	Close() error
}

// audioOpener 打开某块虚拟屏的声音流；route 为空由 helper 选择。
type audioOpener interface {
	OpenAudio(ctx context.Context, serial string, id int) (audioStream, string, error)
}

// helperAudio 把 vdisplay 客户端适配成 audioOpener。
type helperAudio struct{ displays *vdisplay.Client }

func (a helperAudio) OpenAudio(ctx context.Context, serial string, id int) (audioStream, string, error) {
	stream, err := a.displays.OpenAudio(ctx, serial, id, "")
	if err != nil {
		return nil, "", err
	}
	return stream, stream.Route, nil
}

// requireAudio 在启动时确认 helper 声明了 audioStream；不声明时直接报错，不静默忽略 --audio。
func requireAudio(ctx context.Context, helper helperHello, serial string) error {
	hello, err := helper.Hello(ctx, serial)
	if err != nil {
		return err
	}
	if !hello.Capabilities["audioStream"] {
		return apperr.New(apperr.CodeUnsupportedAPI, "This displayd build cannot forward audio; restart it with a newer helper.", false, nil)
	}
	return nil
}

// audio 把一个 Opus 包或配置排给查看者；积压时丢旧声音包，不因为声音断开查看者。
func (v *viewer) audio(data []byte) {
	count := 0
	for _, item := range v.queue {
		if item.media == audioMedia {
			count++
		}
	}
	if count >= audioBacklog {
		v.dropMedia(audioMedia)
	}
	if len(v.queue) >= outboxLimit-2 {
		return
	}
	v.enqueue(outbound{op: wsBinary, data: data, media: audioMedia})
}

func (h *hub) audioListeners() bool {
	for v := range h.viewers {
		if v.audioOn && !v.closed {
			return true
		}
	}
	return false
}

// setAudio 处理查看者的 {"type":"audio","on":bool}；只读查看者也可以听。
func (h *hub) setAudio(v *viewer, on *bool) {
	if h.audio == nil {
		v.fail("Audio is not enabled for this session; restart assist with --audio.")
		return
	}
	if on == nil {
		v.fail("audio messages need on:true or on:false.")
		return
	}
	v.audioOn = *on
	if *on {
		v.control(h.audioState)
		if h.audioConfig != nil {
			v.audio(h.audioConfig)
		}
	}
	notify(h.audioWake)
}

func (h *hub) broadcastAudio(msg message) {
	h.audioState = msg
	for v := range h.viewers {
		if v.audioOn {
			v.control(msg)
		}
	}
}

// runAudio 有人打开声音时连 helper，按包转发；没人听 30 秒后断开。
// helper 因该屏应用变化结束时立刻重连，其它结束或打开失败时稍后重试。
func (h *hub) runAudio() {
	if h.audio == nil {
		return
	}
	retry := time.Duration(0)
	for {
		if retry > 0 && !delay(h.ctx, retry) {
			return
		}
		retry = 0
		h.mu.Lock()
		listening := h.audioListeners()
		h.mu.Unlock()
		if !listening {
			if !waitUntil(h.ctx, h.audioWake) {
				return
			}
			continue
		}
		stream, route, err := h.audio.OpenAudio(h.ctx, h.config.Serial, h.config.Display)
		if err != nil {
			if h.ctx.Err() != nil {
				return
			}
			h.log("audio unavailable: %s", apperr.Protocol(err).Message)
			h.mu.Lock()
			h.broadcastAudio(message{"type": "audio", "state": "unavailable", "message": apperr.Protocol(err).Message})
			h.mu.Unlock()
			retry = 10 * time.Second
			continue
		}
		h.mu.Lock()
		h.audioConfig = nil
		h.broadcastAudio(message{"type": "audio", "state": "on", "route": route, "codec": "opus", "sampleRate": 48000, "channels": 2})
		h.mu.Unlock()
		reason := h.pumpAudio(stream)
		_ = stream.Close()
		h.mu.Lock()
		h.audioConfig = nil
		h.broadcastAudio(message{"type": "audio", "state": "stopped", "reason": reason})
		h.mu.Unlock()
		switch reason {
		case "appsChanged":
			retry = 500 * time.Millisecond
		case "idle", "closed":
		default:
			retry = 5 * time.Second
		}
	}
}

// pumpAudio 读包并转发，返回结束原因：idle（没人听）、closed（会话结束）或 helper 给的原因。
func (h *hub) pumpAudio(stream audioStream) string {
	packets := make(chan vdisplay.AudioPacket, 8)
	failed := make(chan error, 1)
	done := make(chan struct{})
	defer close(done)
	go func() {
		defer close(packets)
		for {
			packet, err := stream.Next()
			if err != nil {
				failed <- err
				return
			}
			select {
			case packets <- packet:
			case <-done:
				return
			}
		}
	}()
	ticker := time.NewTicker(time.Second)
	defer ticker.Stop()
	quietSince := time.Time{}
	for {
		select {
		case <-h.ctx.Done():
			return "closed"
		case packet, ok := <-packets:
			if !ok {
				err := <-failed
				var ended *vdisplay.AudioEnded
				if errors.As(err, &ended) {
					return ended.Reason
				}
				h.log("audio stream: %v", err)
				return "captureFailed"
			}
			frame := encodeFrame(opusCodec, packet.Type == vdisplay.AudioPacketConfig, 0, 0,
				time.Duration(packet.PTS)*time.Microsecond, packet.Payload)
			h.mu.Lock()
			if packet.Type == vdisplay.AudioPacketConfig {
				h.audioConfig = frame
			}
			for v := range h.viewers {
				if v.audioOn {
					v.audio(frame)
				}
			}
			h.mu.Unlock()
		case now := <-ticker.C:
			h.mu.Lock()
			listening := h.audioListeners()
			h.mu.Unlock()
			if listening {
				quietSince = time.Time{}
			} else if quietSince.IsZero() {
				quietSince = now
			} else if now.Sub(quietSince) >= audioIdleClose {
				return "idle"
			}
		}
	}
}
