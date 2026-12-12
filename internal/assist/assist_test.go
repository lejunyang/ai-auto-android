package assist

// 测试用途：验证帧头和访问单元、操作权、手势合成、滚轮、队列以及编码回落。

import (
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"io"
	"reflect"
	"testing"
	"testing/synctest"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
)

func TestFrameHeader(t *testing.T) {
	frame := encodeFrame(3, true, 906, 1088, 1234*time.Millisecond, []byte{9, 8, 7})
	if !bytes.Equal(frame[:4], []byte{1, 3, 1, 0}) ||
		binary.BigEndian.Uint32(frame[4:]) != 906 || binary.BigEndian.Uint32(frame[8:]) != 1088 ||
		binary.BigEndian.Uint16(frame[12:]) != 24 || binary.BigEndian.Uint16(frame[14:]) != 0 ||
		binary.BigEndian.Uint64(frame[16:]) != 1234 || !bytes.Equal(frame[24:], []byte{9, 8, 7}) {
		t.Fatalf("header = %x", frame)
	}
}

func TestAnnexBFinalFrameFlushesWithoutNextStartCode(t *testing.T) {
	sps := []byte{0x67, 0x64, 0, 0x28, 0xc0}
	pps := []byte{0x68, 0xee, 0x80}
	idr := []byte{0x65, 0x80, 0x55}
	secondSlice := []byte{0x65, 0x40, 0x42}
	delta := []byte{0x41, 0x80, 0x55}
	wantKey := appendNAL(appendNAL(appendNAL(appendNAL(nil, sps), pps), idr), secondSlice)
	data := append(append([]byte{0, 0, 1}, sps...), wantKey[len(sps)+4:]...)
	data = appendNAL(data, delta)
	reader, writer := io.Pipe()
	defer writer.Close()
	defer reader.Close()
	units := make(chan accessUnit, 4)
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	go func() { _ = readAnnexB(ctx, reader, func(unit accessUnit) { units <- unit }) }()
	for _, part := range [][]byte{data[:1], data[1:7], data[7:20], data[20 : len(data)-1], data[len(data)-1:]} {
		if _, err := writer.Write(part); err != nil {
			t.Fatal(err)
		}
	}
	for index, want := range [][]byte{wantKey, appendNAL(nil, delta)} {
		select {
		case unit := <-units:
			if !bytes.Equal(unit.data, want) || unit.key != (index == 0) || (index == 0 && unit.webcodecs != "avc1.640028") {
				t.Fatalf("unit %d = %x key=%t codec=%s", index, unit.data, unit.key, unit.webcodecs)
			}
		case <-time.After(3 * frameIdle):
			t.Fatalf("unit %d missing while pipe remains open", index)
		}
	}
}

func TestAnnexBIdleFlushChecksFollowingBytes(t *testing.T) {
	frame := appendNAL(nil, []byte{0x41, 0x80, 0x17, 0x08, 0xc0})
	next := appendNAL(nil, []byte{0x41, 0x80, 0x44})
	for _, tc := range []struct {
		name    string
		wait    time.Duration
		corrupt bool
	}{
		{"短间隔拼完整帧", frameIdle / 2, false},
		{"长间隔中止损坏流", frameIdle + time.Millisecond, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				reader, writer := io.Pipe()
				defer reader.Close()
				defer writer.Close()
				units := make(chan accessUnit, 3)
				result := make(chan error, 1)
				go func() { result <- readAnnexB(t.Context(), reader, func(unit accessUnit) { units <- unit }) }()
				split := len(frame) - 2
				if _, err := writer.Write(frame[:split]); err != nil {
					t.Fatal(err)
				}
				time.Sleep(tc.wait)
				synctest.Wait()
				want := frame
				if tc.corrupt {
					want = frame[:split]
					if len(units) != 1 {
						t.Fatal("expected a tentative unit at the idle deadline")
					}
				} else if len(units) != 0 {
					t.Fatal("unit emitted before the idle deadline")
				}
				if _, err := writer.Write(append(append([]byte(nil), frame[split:]...), next...)); err != nil {
					t.Fatal(err)
				}
				_ = writer.Close()
				if err := <-result; tc.corrupt && !errors.Is(err, errIdleSplit) || !tc.corrupt && !errors.Is(err, io.EOF) {
					t.Fatalf("reader result = %v", err)
				}
				if len(units) == 0 || !bytes.Equal((<-units).data, want) {
					t.Fatal("wrong first unit")
				}
				if !tc.corrupt {
					if len(units) == 0 || !bytes.Equal((<-units).data, next) {
						t.Fatal("wrong next unit")
					}
				}
				if len(units) != 0 {
					t.Fatal("reader emitted data after the corrupt unit")
				}
			})
		})
	}
}

func TestAnnexBAcceptsSplitStartCodeAfterIdle(t *testing.T) {
	unit := appendNAL(nil, []byte{0x41, 0x80, 0x17})
	var output [][]byte
	parser := annexB{emit: func(au accessUnit) { output = append(output, au.data) }}
	withPrefix := append(append([]byte(nil), unit...), unit[:2]...)
	for _, part := range [][]byte{withPrefix, unit[2:3], unit[3:]} {
		if err := parser.push(part); err != nil {
			t.Fatal(err)
		}
		if err := parser.flush(true); err != nil {
			t.Fatal(err)
		}
	}
	if !reflect.DeepEqual(output, [][]byte{unit, unit}) {
		t.Fatalf("units = %x", output)
	}
}

func TestDeviceIdentityPrefersHardwareSerial(t *testing.T) {
	initial := deviceIdentity{model: "Samsung", hardwareSerial: "ABC"}
	if initial.matches(deviceIdentity{model: "Samsung", hardwareSerial: "DEF"}) ||
		!initial.matches(deviceIdentity{model: "Renamed", hardwareSerial: "ABC"}) ||
		!initial.matches(deviceIdentity{model: "Samsung"}) ||
		initial.matches(deviceIdentity{model: "Different"}) {
		t.Fatal("device identity did not prefer the hardware serial with model fallback")
	}
}

func testHub(t *testing.T, args ...string) *hub {
	t.Helper()
	options, err := ParseOptions(append([]string{"--device", "TEST"}, args...))
	if err != nil {
		t.Fatal(err)
	}
	return newHub(context.Background(), options, nil, deviceInfo{Serial: "TEST"}, adb.PrimaryDisplay{Width: 1000, Height: 2000}, io.Discard)
}

func testViewer(h *hub) *viewer {
	v := &viewer{wake: make(chan struct{}, 1)}
	h.join(v)
	return v
}

func send(h *hub, v *viewer, msg string, at time.Time) {
	h.receive(v, wsText, []byte(msg), at)
}

func TestHelloFallbackAndControlTransfer(t *testing.T) {
	h := testHub(t)
	a, b := testViewer(h), testViewer(h)
	now := time.Now()
	if h.holder != a || a.mode != jpegCodec || b.mode != jpegCodec {
		t.Fatal("initial mode/holder")
	}
	send(h, b, `{"type":"hello","accept":["vp9","h264","jpeg"]}`, now)
	if b.mode != videoCodec || !b.awaitKey {
		t.Fatal("hello did not prefer supported H.264")
	}
	send(h, b, `{"type":"hello","accept":["vp9"]}`, now)
	if b.mode != videoCodec || !bytes.Contains(b.queue[len(b.queue)-1].data, []byte(`"type":"error"`)) {
		t.Fatal("unsupported hello changed mode")
	}
	h.disableVideo()
	if b.mode != jpegCodec || !reflect.DeepEqual(h.codecs, []string{"jpeg"}) ||
		!bytes.Contains(b.queue[len(b.queue)-1].data, []byte(`"type":"mode"`)) {
		t.Fatal("fallback failed")
	}
	send(h, b, `{"type":"tap","x":1,"y":2}`, now)
	if len(h.inputs) != 0 {
		t.Fatal("viewer without control queued action")
	}
	send(h, a, `{"type":"tap","x":1,"y":2}`, now)
	send(h, b, `{"type":"take"}`, now)
	if h.holder != b || len(h.inputs) != 0 {
		t.Fatal("take failed to clear old input")
	}
	h.leave(b)
	if h.holder != nil {
		t.Fatal("holder was not cleared")
	}
	send(h, a, `{"type":"tap","x":1,"y":2}`, now)
	if h.holder != a || h.inputs[0].from != (point{1, 2}) {
		t.Fatal("input did not claim free control")
	}

	readonly := testHub(t, "--view-only")
	viewer := testViewer(readonly)
	send(readonly, viewer, `{"type":"take"}`, now)
	send(readonly, viewer, `{"type":"tap","x":1,"y":2}`, now)
	if readonly.holder != nil || len(readonly.inputs) != 0 {
		t.Fatal("view-only allowed input")
	}
}

func TestTouchThresholdsAndScreenChange(t *testing.T) {
	now := time.Now()
	from := touch{point: point{100, 200}, down: now}
	for _, tc := range []struct {
		end  point
		hold time.Duration
		name string
		ms   int
	}{
		{point{115, 200}, 499 * time.Millisecond, "tap", 0},
		{point{115, 200}, 500 * time.Millisecond, "longpress", 500},
		{point{115, 200}, 6 * time.Second, "longpress", 5000},
		{point{116, 200}, 20 * time.Millisecond, "swipe", 80},
		{point{116, 200}, 4 * time.Second, "swipe", 3000},
	} {
		got := finishTouch(from, tc.end, 1000, now.Add(tc.hold))
		if got.name != tc.name || got.duration != tc.ms || got.from != from.point {
			t.Fatalf("gesture = %+v", got)
		}
	}
	h := testHub(t)
	v := testViewer(h)
	send(h, v, `{"type":"mouse","action":"down","x":0.35,"y":0.56}`, now)
	h.changeScreen(adb.PrimaryDisplay{Width: 2000, Height: 1000, Rotation: 1})
	send(h, v, `{"type":"mouse","action":"up","x":0.35,"y":0.56}`, now)
	if len(h.inputs) != 0 {
		t.Fatal("old touch crossed a screen change")
	}
	send(h, v, `{"type":"mouse","action":"down","x":1.3,"y":0.5605}`, now)
	send(h, v, `{"type":"mouse","action":"up","x":1,"y":0.56}`, now)
	if got := h.inputs[0].from; got != (point{1999, 561}) {
		t.Fatalf("normalized pixel = %v", got)
	}
	if pixel(-1, 2000) != 0 {
		t.Fatal("did not clamp negative coordinates")
	}
	h.suspendScreen()
	send(h, v, `{"type":"tap","x":1,"y":2}`, now)
	if len(h.inputs) != 0 || h.hasMode(jpegCodec) {
		t.Fatal("capture or input continued while the screen was unavailable")
	}
	h.changeScreen(adb.PrimaryDisplay{Width: 2000, Height: 1000, Rotation: 1})
	if !h.hasMode(jpegCodec) || !bytes.Contains(v.queue[len(v.queue)-1].data, []byte(`"type":"screen"`)) {
		t.Fatal("display recovery did not restart capture with a screen message")
	}
}

func TestWheelMergeInputLimitAndRelease(t *testing.T) {
	h := testHub(t)
	v := testViewer(h)
	now := time.Now()
	send(h, v, `{"type":"mouse","action":"wheel","x":0.5,"y":0.5,"dy":120}`, now)
	send(h, v, `{"type":"mouse","action":"wheel","x":0.6,"y":0.6,"dy":60}`, now)
	select {
	case <-h.inputWake:
	case <-time.After(time.Second):
		t.Fatal("wheel failed to flush")
	}
	h.mu.Lock()
	if len(h.inputs) != 1 || h.inputs[0].from != (point{500, 1000}) || h.inputs[0].to != (point{500, 400}) {
		t.Errorf("wheel actions = %+v", h.inputs)
	}
	h.mu.Unlock()
	for range inputLimit {
		send(h, v, `{"type":"tap","x":7,"y":9}`, now)
	}
	if len(h.inputs) != inputLimit || !bytes.Contains(v.queue[len(v.queue)-1].data, []byte("queue is full")) {
		t.Fatalf("input limit = %d", len(h.inputs))
	}
	send(h, v, `{"type":"mouse","action":"down","x":0,"y":0}`, now)
	send(h, v, `{"type":"release"}`, now)
	if len(h.inputs) != 0 || v.touch != nil {
		t.Fatal("release left pending input")
	}
}

func TestSlowViewerDropsVideoUntilKeyAndKeepsLatestJPEG(t *testing.T) {
	slow, fast := &viewer{}, &viewer{}
	stream := message{"type": "stream"}
	for range videoBacklog + 2 {
		slow.video([]byte{3}, false, stream)
		fast.video([]byte{3}, false, stream)
		fast.queue = nil
	}
	if len(slow.queue) != 0 || !slow.awaitKey || fast.awaitKey {
		t.Fatal("backlog affected wrong viewer")
	}
	slow.video([]byte{9}, true, stream)
	if slow.awaitKey || len(slow.queue) != 2 || slow.queue[0].op != wsText || slow.queue[1].data[0] != 9 {
		t.Fatal("keyframe failed to restart slow viewer")
	}
	slow.jpeg([]byte{1})
	slow.jpeg([]byte{2})
	if len(slow.queue) != 3 || slow.queue[2].data[0] != 2 {
		t.Fatal("JPEG queue must retain only latest frame")
	}
}
