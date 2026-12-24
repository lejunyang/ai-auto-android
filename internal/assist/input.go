package assist

// 功能用途：将人工输入合成为类型化 ADB 动作，并串行执行有界队列中的操作。

import (
	"context"
	"encoding/json"
	"math"
	"slices"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

const (
	inputLimit  = 16
	wheelWindow = 70 * time.Millisecond
)

type point struct{ x, y int }
type touch struct {
	point
	down time.Time
	// last 是跟手模式最后送出的位置，取消手势时沿用它。
	last point
	// second 是多指跟手时第二根手指的当前位置，未按下为 nil。
	second *point
}
type wheel struct {
	point
	dx, dy float64
	timer  *time.Timer
}

type viewerMessage struct {
	Type   string
	Action string
	Accept []string
	X, Y   *float64
	DX, DY float64
	Key    string
	Text   *string
	// On 只用于 audio 消息：查看者打开或关掉声音。
	On *bool
}

type action struct {
	name      string
	from, to  point
	duration  int
	key, text string
	// 跟手模式：motion 是 down/move/up/cancel，gesture 指向所属手势，receipt 是抬起时回执用的手势分类。
	motion  string
	gesture *touch
	receipt *action
	// pointer 是跟手事件的手指编号，0 为主手指，1 为多指时的第二根。
	pointer int
}

// motionSink 是 helper 虚拟屏的跟手注入会话；为空时按松手合成 tap/longpress/swipe。
type motionSink interface {
	Send(ctx context.Context, action string, x, y int) error
	SendPointer(ctx context.Context, action string, pointer, x, y int) error
	Close(ctx context.Context) error
}

type queuedInput struct {
	viewer *viewer
	action
}

var browserKeys = map[string]string{
	"Back": "BACK", "Home": "HOME", "AppSwitch": "RECENTS", "Power": "POWER",
	"VolumeUp": "VOLUME_UP", "VolumeDown": "VOLUME_DOWN", "Enter": "ENTER",
	"Backspace": "DELETE", "Delete": "FORWARD_DEL", "Tab": "TAB", "Escape": "BACK",
	"ArrowUp": "DPAD_UP", "ArrowDown": "DPAD_DOWN", "ArrowLeft": "DPAD_LEFT", "ArrowRight": "DPAD_RIGHT",
}

func (v *viewer) fail(reason string) {
	v.control(message{"type": "error", "message": reason})
}

func (h *hub) receive(v *viewer, opcode byte, data []byte, now time.Time) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if v.closed || h.ctx.Err() != nil {
		return
	}
	var msg viewerMessage
	if opcode != wsText || json.Unmarshal(data, &msg) != nil {
		v.fail("Expected a JSON text message.")
		return
	}
	switch msg.Type {
	case "hello":
		h.hello(v, msg.Accept)
	case "keyframe":
		if v.mode == jpegCodec {
			v.jpeg(h.lastJPEG)
		} else {
			h.requestVideoKey(v)
		}
	case "take":
		if h.config.ViewOnly {
			v.fail("This assist session is view-only.")
		} else {
			h.changeHolder(v)
		}
	case "release":
		h.clearInputs(v)
	case "audio":
		h.setAudio(v, msg.On)
	case "mouse", "tap", "key", "text", "touch":
		h.receiveInput(v, msg, now)
	default:
		v.fail("Unknown assist message type.")
	}
}

func (h *hub) hello(v *viewer, accept []string) {
	for _, codec := range accept {
		if !slices.Contains(h.codecs, codec) {
			continue
		}
		if v.mode != codec {
			v.dropMedia("")
			v.mode = codec
		}
		v.control(message{"type": "mode", "mode": message{"codec": codec}})
		if codec == jpegCodec {
			v.jpeg(h.lastJPEG)
		} else {
			h.requestVideoKey(v)
		}
		h.updatePipelines()
		return
	}
	v.fail("None of the requested codecs are available.")
}

func (h *hub) requestVideoKey(v *viewer) {
	v.dropMedia(videoCodec)
	v.awaitKey, v.needStream = true, true
	if h.stream != nil {
		notify(h.keyRequest)
	}
}

func (h *hub) receiveInput(v *viewer, msg viewerMessage, now time.Time) {
	if msg.Type == "key" && msg.Action == "up" {
		return
	}
	if h.config.ViewOnly || (h.holder != nil && h.holder != v) {
		v.fail("You do not have control of this device.")
		return
	}
	if !h.screenValid {
		v.fail("The " + h.source.name() + " is temporarily unavailable.")
		return
	}
	var next action
	switch msg.Type {
	case "mouse":
		h.mouse(v, msg, now)
		return
	case "touch":
		h.secondTouch(v, msg)
		return
	case "tap":
		if msg.X == nil || msg.Y == nil || !isPixel(*msg.X, h.screen.Width) || !isPixel(*msg.Y, h.screen.Height) {
			v.fail("Tap coordinates must be integer pixels inside the current screen.")
			return
		}
		next = action{name: "tap", from: point{int(*msg.X), int(*msg.Y)}}
	case "key":
		if msg.Action != "down" || browserKeys[msg.Key] == "" {
			v.fail("Unsupported key or key action.")
			return
		}
		next = action{name: "key", key: msg.Key}
	case "text":
		if msg.Text == nil {
			v.fail("Expected a text string.")
			return
		}
		next = action{name: "text", text: *msg.Text}
	}
	h.changeHolder(v)
	h.flushWheel(v)
	h.enqueueInput(v, next)
}

func isPixel(p float64, extent int) bool {
	return p >= 0 && p < float64(extent) && p == math.Trunc(p)
}

func pixel(p float64, extent int) int {
	return min(extent-1, int(math.Round(max(0, min(1, p))*float64(extent))))
}

func (h *hub) mouse(v *viewer, msg viewerMessage, now time.Time) {
	if h.motion != nil && msg.Action != "wheel" {
		h.liveMouse(v, msg, now)
		return
	}
	if msg.Action == "move" || (msg.Action == "up" && v.touch == nil) {
		return
	}
	if msg.X == nil || msg.Y == nil {
		v.fail("Expected normalized mouse coordinates.")
		return
	}
	w, height := h.screen.Width, h.screen.Height
	target := point{pixel(*msg.X, w), pixel(*msg.Y, height)}
	switch msg.Action {
	case "down":
		h.changeHolder(v)
		h.flushWheel(v)
		v.touch = &touch{point: target, down: now}
	case "up":
		h.flushWheel(v)
		h.enqueueInput(v, finishTouch(*v.touch, target, min(w, height), now))
		v.touch = nil
	case "wheel":
		if msg.DX != 0 || msg.DY != 0 {
			h.changeHolder(v)
			h.roll(v, target, msg.DX, msg.DY)
		}
	default:
		v.fail("Unsupported mouse action.")
	}
}

// liveMouse 把按下、移动、抬起原样排队转发；队尾仍未执行的移动直接改坐标，慢设备上不堆积旧位置。
func (h *hub) liveMouse(v *viewer, msg viewerMessage, now time.Time) {
	if msg.Action != "down" && msg.Action != "move" && msg.Action != "up" {
		v.fail("Unsupported mouse action.")
		return
	}
	if msg.Action != "down" && v.touch == nil {
		return
	}
	if msg.X == nil || msg.Y == nil {
		v.fail("Expected normalized mouse coordinates.")
		return
	}
	w, height := h.screen.Width, h.screen.Height
	target := point{pixel(*msg.X, w), pixel(*msg.Y, height)}
	switch msg.Action {
	case "down":
		h.changeHolder(v)
		h.flushWheel(v)
		if v.touch != nil {
			h.cancelTouch(v)
		}
		t := &touch{point: target, down: now, last: target}
		if h.enqueueInput(v, action{name: "motion", motion: "down", from: target, gesture: t}) {
			v.touch = t
		}
	case "move":
		if target == v.touch.last {
			return
		}
		v.touch.last = target
		if n := len(h.inputs); n > 0 {
			tail := &h.inputs[n-1]
			if tail.viewer == v && tail.motion == "move" && tail.gesture == v.touch && tail.pointer == 0 {
				tail.from = target
				return
			}
		}
		h.enqueueInput(v, action{name: "motion", motion: "move", from: target, gesture: v.touch})
	case "up":
		h.flushWheel(v)
		// 主手指先抬起时，先把仍按着的第二根手指抬起，设备上不留悬空手指，回执仍按主手指分类。
		if second := v.touch.second; second != nil {
			h.forceInput(v, action{name: "motion", motion: "up", from: *second, gesture: v.touch, pointer: 1})
			v.touch.second = nil
		}
		gesture := finishTouch(*v.touch, target, min(w, height), now)
		h.forceInput(v, action{name: "motion", motion: "up", from: target, gesture: v.touch, receipt: &gesture})
		v.touch = nil
	}
}

// secondTouch 转发多指跟手的第二根手指，只在主手指按着时有效；取消随主手指的整个手势一起发出。
func (h *hub) secondTouch(v *viewer, msg viewerMessage) {
	if !h.device.MultiTouch || h.motion == nil {
		v.fail("Multi-touch is not available for this display.")
		return
	}
	if msg.Action != "down" && msg.Action != "move" && msg.Action != "up" {
		v.fail("Unsupported touch action.")
		return
	}
	if msg.X == nil || msg.Y == nil {
		v.fail("Expected normalized touch coordinates.")
		return
	}
	t := v.touch
	if t == nil || (msg.Action != "down" && t.second == nil) {
		return
	}
	target := point{pixel(*msg.X, h.screen.Width), pixel(*msg.Y, h.screen.Height)}
	switch msg.Action {
	case "down":
		if t.second != nil {
			return
		}
		if h.enqueueInput(v, action{name: "motion", motion: "down", from: target, gesture: t, pointer: 1}) {
			t.second = &target
		}
	case "move":
		if target == *t.second {
			return
		}
		*t.second = target
		if n := len(h.inputs); n > 0 {
			tail := &h.inputs[n-1]
			if tail.viewer == v && tail.motion == "move" && tail.gesture == t && tail.pointer == 1 {
				tail.from = target
				return
			}
		}
		h.enqueueInput(v, action{name: "motion", motion: "move", from: target, gesture: t, pointer: 1})
	case "up":
		h.forceInput(v, action{name: "motion", motion: "up", from: target, gesture: t, pointer: 1})
		t.second = nil
	}
}

// cancelTouch 为已转发按下的手势补一个取消，绕过队列上限，确保设备上不留悬空手指。
func (h *hub) cancelTouch(v *viewer) {
	t := v.touch
	v.touch = nil
	if h.motion == nil || t == nil {
		return
	}
	h.forceInput(v, action{name: "motion", motion: "cancel", from: t.last, gesture: t})
}

func finishTouch(start touch, end point, shortSide int, now time.Time) action {
	held := int(now.Sub(start.down).Milliseconds())
	distance := math.Hypot(float64(start.x-end.x), float64(start.y-end.y))
	if distance <= 0.015*float64(shortSide) {
		if held < 500 {
			return action{name: "tap", from: start.point}
		}
		return action{name: "longpress", from: start.point, duration: min(held, 5000)}
	}
	return action{name: "swipe", from: start.point, to: end, duration: max(80, min(3000, held))}
}

func (h *hub) roll(v *viewer, start point, dx, dy float64) {
	if v.wheel == nil {
		w := &wheel{point: start}
		v.wheel = w
		// 固定窗口合并事件，持续滚动时也能周期性地送出一次滑动。
		w.timer = time.AfterFunc(wheelWindow, func() {
			h.mu.Lock()
			defer h.mu.Unlock()
			if v.wheel == w {
				h.flushWheel(v)
			}
		})
	}
	v.wheel.dx += max(-1000, min(1000, dx))
	v.wheel.dy += max(-1000, min(1000, dy))
}

func (h *hub) flushWheel(v *viewer) {
	w := v.wheel
	if w == nil {
		return
	}
	w.timer.Stop()
	v.wheel = nil
	if h.holder != v || v.closed || h.ctx.Err() != nil {
		return
	}
	width, height := h.screen.Width, h.screen.Height
	end := point{
		pixel(float64(w.x)/float64(width)-max(-0.35, min(0.35, w.dx/600)), width),
		pixel(float64(w.y)/float64(height)-max(-0.35, min(0.35, w.dy/600)), height),
	}
	if end != w.point {
		h.enqueueInput(v, action{name: "swipe", from: w.point, to: end, duration: 200})
	}
}

func (h *hub) enqueueInput(v *viewer, a action) bool {
	if len(h.inputs) >= inputLimit {
		v.fail("The input queue is full.")
		return false
	}
	h.forceInput(v, a)
	return true
}

// forceInput 只用于抬起与取消：它们结束已开始的手势，丢弃会让设备上的手指一直按着。
func (h *hub) forceInput(v *viewer, a action) {
	h.inputs = append(h.inputs, queuedInput{viewer: v, action: a})
	notify(h.inputWake)
}

func (h *hub) clearInputs(v *viewer) {
	if v.wheel != nil {
		v.wheel.timer.Stop()
		v.wheel = nil
	}
	h.inputs = slices.DeleteFunc(h.inputs, func(a queuedInput) bool { return a.viewer == v })
	h.cancelTouch(v)
}

func (h *hub) runInputs() {
	for h.ctx.Err() == nil {
		h.mu.Lock()
		if len(h.inputs) == 0 {
			h.mu.Unlock()
			select {
			case <-h.ctx.Done():
			case <-h.inputWake:
			}
			continue
		}
		next := h.inputs[0]
		h.inputs[0] = queuedInput{}
		h.inputs = h.inputs[1:]
		h.mu.Unlock()
		h.executeInput(next)
	}
}

func (h *hub) executeInput(next queuedInput) {
	serial := h.config.Serial
	a := next.action
	if a.name == "motion" {
		h.executeMotion(next)
		return
	}
	result := message{"type": "input", "action": a.name}
	var err error
	switch a.name {
	case "tap":
		_, err = h.client.Tap(h.ctx, serial, a.from.x, a.from.y)
	case "longpress":
		_, err = h.client.LongPress(h.ctx, serial, a.from.x, a.from.y, a.duration)
		result["durationMs"] = a.duration
	case "swipe":
		_, err = h.client.Swipe(h.ctx, serial, a.from.x, a.from.y, a.to.x, a.to.y, a.duration)
		result["x2"], result["y2"] = a.to.x, a.to.y
		result["durationMs"] = a.duration
	case "key":
		_, err = h.client.Key(h.ctx, serial, browserKeys[a.key])
		result["key"] = a.key
	case "text":
		if h.unicode != nil && !isASCII(a.text) {
			var raw json.RawMessage
			raw, err = h.unicode.InsertText(h.ctx, serial, h.device.DisplayID, a.text)
			if err == nil {
				result["mode"] = insertMode(raw)
			}
		} else {
			_, err = h.client.Text(h.ctx, serial, a.text)
		}
	}
	switch a.name {
	case "tap", "longpress", "swipe":
		result["x"], result["y"] = a.from.x, a.from.y
	}
	result["ok"] = err == nil
	if err != nil {
		result["message"] = apperr.Protocol(err).Message
	}
	if a.name == "text" {
		h.log("input text bytes=%d ok=%t", len(a.text), err == nil)
	} else {
		h.log("input %s ok=%t", a.name, err == nil)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	next.viewer.control(result)
	// 文本字符错误按输入约定同时发出面向人的说明。
	if err != nil && a.name == "text" && apperr.Protocol(err).Code == apperr.CodeInvalidArgument {
		next.viewer.fail(apperr.Protocol(err).Message)
	}
}

// isASCII 判断文字能否走 input text；只有非 ASCII 才需要 App Bridge。
func isASCII(text string) bool {
	for i := 0; i < len(text); i++ {
		if text[i] >= 0x80 {
			return false
		}
	}
	return true
}

// insertMode 取出 Bridge 应答里的 insert/replace；读不出时报 unknown，不把应答其余字段转给浏览器。
func insertMode(raw json.RawMessage) string {
	var reply struct {
		Mode string `json:"mode"`
	}
	if json.Unmarshal(raw, &reply) == nil && (reply.Mode == "insert" || reply.Mode == "replace") {
		return reply.Mode
	}
	return "unknown"
}

// executeMotion 转发一条跟手事件。只有抬起回执手势分类；按下或移动失败时放弃该手势剩余的排队事件并补发取消，避免连串报错。
func (h *hub) executeMotion(next queuedInput) {
	a := next.action
	err := h.motion.SendPointer(h.ctx, a.motion, a.pointer, a.from.x, a.from.y)
	if a.motion != "move" || err != nil {
		h.log("input motion %s pointer=%d ok=%t", a.motion, a.pointer, err == nil)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	if a.motion == "cancel" {
		return
	}
	if err != nil {
		if next.viewer.touch == a.gesture {
			next.viewer.touch = nil
		}
		h.inputs = slices.DeleteFunc(h.inputs, func(q queuedInput) bool { return q.gesture == a.gesture })
		// 抬起已被丢弃；补一个取消，按下若已在设备上生效也不会留下悬空手指。
		h.forceInput(next.viewer, action{name: "motion", motion: "cancel", from: a.from, gesture: a.gesture})
		next.viewer.control(message{"type": "input", "action": "motion", "ok": false, "message": apperr.Protocol(err).Message})
		return
	}
	if a.motion != "up" || a.receipt == nil {
		return
	}
	shown := *a.receipt
	result := message{"type": "input", "action": shown.name, "live": true, "ok": true, "x": shown.from.x, "y": shown.from.y}
	switch shown.name {
	case "longpress":
		result["durationMs"] = shown.duration
	case "swipe":
		result["x2"], result["y2"] = shown.to.x, shown.to.y
		result["durationMs"] = shown.duration
	}
	next.viewer.control(result)
}
