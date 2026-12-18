package assist

// 测试用途：验证虚拟屏跟手模式的按下、移动合并、抬起回执、取消补发与失败收尾，以及 helper 推流的尺寸与关键帧请求。

import (
	"bytes"
	"context"
	"errors"
	"io"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type sentMotion struct {
	action string
	x, y   int
}

type fakeMotion struct {
	sent     []sentMotion
	pointers []int
	fail     map[string]error
}

func (f *fakeMotion) Send(ctx context.Context, action string, x, y int) error {
	return f.SendPointer(ctx, action, 0, x, y)
}
func (f *fakeMotion) SendPointer(_ context.Context, action string, pointer, x, y int) error {
	f.sent = append(f.sent, sentMotion{action, x, y})
	f.pointers = append(f.pointers, pointer)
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

type fakeVideoSource struct {
	primarySource
	stream *fakeStream
}

func (f fakeVideoSource) startVideo(context.Context, adb.PrimaryDisplay, int, int, string) (videoStream, error) {
	return f.stream, nil
}
func (fakeVideoSource) segmentLimit() time.Duration { return time.Hour }

type fakeStream struct {
	*io.PipeReader
	keys chan struct{}
}

func (s *fakeStream) Close() error      { return s.PipeReader.Close() }
func (s *fakeStream) size() (int, int)  { return 720, 1280 }
func (s *fakeStream) requestKey() error { s.keys <- struct{}{}; return nil }

// helper 推流用流头里的实际尺寸，关键帧请求转给编码器而不是重启整段。
func TestHelperStreamUsesItsSizeAndRequestsKeys(t *testing.T) {
	h := testHub(t)
	reader, writer := io.Pipe()
	stream := &fakeStream{PipeReader: reader, keys: make(chan struct{}, 1)}
	h.source = fakeVideoSource{stream: stream}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() {
		_, err, _ := h.videoSegment(ctx, h.screen, 500, 1000, time.Now())
		done <- err
	}()
	key := []byte{0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1f, 0xaa, 0, 0, 0, 1, 0x68, 0xce, 0, 0, 0, 1, 0x65, 0x88, 0x84, 0, 0, 0, 1, 0x41, 0x9a}
	if _, err := writer.Write(key); err != nil {
		t.Fatal(err)
	}
	deadline := time.Now().Add(2 * time.Second)
	for {
		h.mu.Lock()
		got := h.stream
		h.mu.Unlock()
		if got != nil {
			if got["width"] != 720 || got["height"] != 1280 {
				t.Fatalf("stream = %v", got)
			}
			break
		}
		if time.Now().After(deadline) {
			t.Fatal("no keyframe published")
		}
		time.Sleep(10 * time.Millisecond)
	}
	notify(h.keyRequest)
	select {
	case <-stream.keys:
	case <-time.After(2 * time.Second):
		t.Fatal("key request was not forwarded")
	}
	select {
	case err := <-done:
		t.Fatalf("segment restarted on key request: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	cancel()
	_ = writer.Close()
	<-done
}

// 多指：第二根手指只在主手指按着时转发；主手指先抬起时先抬起第二根，回执仍按主手指分类。
func TestLiveTouchSecondPointer(t *testing.T) {
	h, m := liveHub(t)
	h.device.MultiTouch = true
	v := testViewer(h)
	now := time.Now()
	send(h, v, `{"type":"touch","action":"down","x":0.5,"y":0.5}`, now)
	if len(h.inputs) != 0 {
		t.Fatal("second pointer without primary was queued")
	}
	send(h, v, `{"type":"mouse","action":"down","x":0.1,"y":0.1}`, now)
	send(h, v, `{"type":"touch","action":"down","x":0.5,"y":0.5}`, now)
	send(h, v, `{"type":"touch","action":"move","x":0.6,"y":0.5}`, now)
	send(h, v, `{"type":"touch","action":"move","x":0.7,"y":0.5}`, now)
	send(h, v, `{"type":"mouse","action":"move","x":0.2,"y":0.1}`, now)
	send(h, v, `{"type":"mouse","action":"up","x":0.2,"y":0.1}`, now.Add(300*time.Millisecond))
	send(h, v, `{"type":"touch","action":"up","x":0.7,"y":0.5}`, now)
	drain(h)
	want := []string{"down", "down", "move", "move", "up", "up"}
	if got := motions(m); len(got) != len(want) {
		t.Fatalf("sent = %v pointers = %v", got, m.pointers)
	}
	for i, action := range want {
		if m.sent[i].action != action {
			t.Fatalf("sent = %v", m.sent)
		}
	}
	if want := []int{0, 1, 1, 0, 1, 0}; !slicesEqual(m.pointers, want) {
		t.Fatalf("pointers = %v, want %v", m.pointers, want)
	}
	if m.sent[2] != (sentMotion{"move", 700, 1000}) {
		t.Fatalf("second pointer moves were not coalesced: %+v", m.sent[2])
	}
	if !bytes.Contains(v.queue[len(v.queue)-1].data, []byte(`"action":"swipe"`)) {
		t.Fatalf("receipt = %s", v.queue[len(v.queue)-1].data)
	}
}

func TestSecondPointerRequiresMultiTouch(t *testing.T) {
	h, _ := liveHub(t)
	v := testViewer(h)
	send(h, v, `{"type":"mouse","action":"down","x":0.1,"y":0.1}`, time.Now())
	send(h, v, `{"type":"touch","action":"down","x":0.5,"y":0.5}`, time.Now())
	if !bytes.Contains(v.queue[len(v.queue)-1].data, []byte("Multi-touch is not available")) {
		t.Fatalf("last = %s", v.queue[len(v.queue)-1].data)
	}
}

func slicesEqual(a, b []int) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}
