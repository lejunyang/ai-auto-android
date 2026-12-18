package assist

// 测试用途：验证虚拟屏跟手模式的按下、移动合并、抬起回执、取消补发与失败收尾，确保设备上不留悬空手指。

import (
	"bytes"
	"context"
	"errors"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type sentMotion struct {
	action string
	x, y   int
}

type fakeMotion struct {
	sent []sentMotion
	fail map[string]error
}

func (f *fakeMotion) Send(_ context.Context, action string, x, y int) error {
	f.sent = append(f.sent, sentMotion{action, x, y})
	return f.fail[action]
}
func (f *fakeMotion) Close(context.Context) error { return nil }

func liveHub(t *testing.T) (*hub, *fakeMotion) {
	h := testHub(t)
	m := &fakeMotion{fail: map[string]error{}}
	h.motion = m
	return h, m
}

// drain 依次执行队列里的输入，与 runInputs 的取出方式一致。
func drain(h *hub) {
	for {
		h.mu.Lock()
		if len(h.inputs) == 0 {
			h.mu.Unlock()
			return
		}
		next := h.inputs[0]
		h.inputs = h.inputs[1:]
		h.mu.Unlock()
		h.executeInput(next)
	}
}

func motions(m *fakeMotion) []string {
	var out []string
	for _, s := range m.sent {
		out = append(out, s.action)
	}
	return out
}

func TestLiveTouchForwardsAndCoalescesMoves(t *testing.T) {
	h, m := liveHub(t)
	v := testViewer(h)
	now := time.Now()
	send(h, v, `{"type":"mouse","action":"down","x":0.1,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"move","x":0.2,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"move","x":0.3,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"move","x":0.4,"y":0.1}`, now)
	if len(h.inputs) != 2 || h.inputs[1].from != (point{400, 200}) {
		t.Fatalf("moves were not coalesced: %+v", h.inputs)
	}
	send(h, v, `{"type":"mouse","action":"up","x":0.4,"y":0.1}`, now.Add(200*time.Millisecond))
	drain(h)
	if got := motions(m); len(got) != 3 || got[0] != "down" || got[1] != "move" || got[2] != "up" {
		t.Fatalf("sent = %v", m.sent)
	}
	if m.sent[2] != (sentMotion{"up", 400, 200}) {
		t.Fatalf("up position = %+v", m.sent[2])
	}
	last := v.queue[len(v.queue)-1].data
	if !bytes.Contains(last, []byte(`"action":"swipe"`)) || !bytes.Contains(last, []byte(`"live":true`)) {
		t.Fatalf("receipt = %s", last)
	}
	if v.touch != nil {
		t.Fatal("touch left open after up")
	}
}

func TestLiveTouchCancelsOnReleaseAndHolderChange(t *testing.T) {
	h, m := liveHub(t)
	a, b := testViewer(h), testViewer(h)
	now := time.Now()
	send(h, a, `{"type":"mouse","action":"down","x":0.5,"y":0.5}`, now)
	drain(h)
	send(h, a, `{"type":"mouse","action":"move","x":0.6,"y":0.5}`, now)
	send(h, b, `{"type":"take"}`, now)
	drain(h)
	if got := motions(m); len(got) != 2 || got[1] != "cancel" || m.sent[1].x != 600 {
		t.Fatalf("holder change did not cancel at the last point: %v", m.sent)
	}
	send(h, b, `{"type":"mouse","action":"down","x":0.5,"y":0.5}`, now)
	send(h, b, `{"type":"release"}`, now)
	drain(h)
	if got := motions(m); got[len(got)-1] != "cancel" || b.touch != nil {
		t.Fatalf("release did not cancel: %v", m.sent)
	}
	// 抬起和取消不受队列上限限制。
	send(h, b, `{"type":"mouse","action":"down","x":0.5,"y":0.5}`, now)
	for range inputLimit {
		send(h, b, `{"type":"tap","x":7,"y":9}`, now)
	}
	send(h, b, `{"type":"mouse","action":"up","x":0.5,"y":0.5}`, now)
	if h.inputs[len(h.inputs)-1].motion != "up" {
		t.Fatal("up was dropped by the queue limit")
	}
}

func TestLiveTouchFailureDropsGestureAndCancels(t *testing.T) {
	h, m := liveHub(t)
	v := testViewer(h)
	now := time.Now()
	m.fail["down"] = apperr.New(apperr.CodeDeviceLocked, "device is credential locked", false, nil)
	send(h, v, `{"type":"mouse","action":"down","x":0.1,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"move","x":0.2,"y":0.1}`, now)
	drain(h)
	if got := motions(m); len(got) != 2 || got[0] != "down" || got[1] != "cancel" {
		t.Fatalf("failure path = %v", m.sent)
	}
	if v.touch != nil || !bytes.Contains(v.queue[len(v.queue)-1].data, []byte("credential locked")) {
		t.Fatal("failure was not reported or touch stayed open")
	}
	// 手势已作废，后续移动与抬起不再发往设备。
	send(h, v, `{"type":"mouse","action":"move","x":0.3,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"up","x":0.3,"y":0.1}`, now)
	if len(h.inputs) != 0 {
		t.Fatal("stale gesture kept sending")
	}
	m.fail["cancel"] = errors.New("ignored")
	m.fail["down"] = nil
	send(h, v, `{"type":"mouse","action":"down","x":0.1,"y":0.1}`, now)
	send(h, v, `{"type":"release"}`, now)
	drain(h)
}
