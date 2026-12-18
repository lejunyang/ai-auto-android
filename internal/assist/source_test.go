package assist

// 测试用途：验证虚拟屏编码按 helper 能力协商、码率换算、helper 所有权校验不回退主屏，以及提示文字随画面来源变化。

import (
	"bytes"
	"context"
	"errors"
	"reflect"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

type fakeDisplays struct {
	list     vdisplay.ListResult
	captured []int
}

func (f *fakeDisplays) List(context.Context, string) (vdisplay.ListResult, error) { return f.list, nil }

func (f *fakeDisplays) OpenStream(context.Context, string, int, int) (*vdisplay.Stream, error) {
	return nil, apperr.New(apperr.CodeUnsupportedAPI, "no stream", false, nil)
}

func (f *fakeDisplays) Capture(_ context.Context, _ string, id int) (adb.Screenshot, error) {
	f.captured = append(f.captured, id)
	return adb.Screenshot{SHA256: "frame"}, nil
}

type fakeHello struct {
	caps  map[string]bool
	calls int
}

func (f *fakeHello) Hello(context.Context, string) (vdisplay.Hello, error) {
	f.calls++
	return vdisplay.Hello{Capabilities: f.caps}, nil
}

func TestDisplayCodecsFollowHelperCapability(t *testing.T) {
	defaults, err := ParseOptions([]string{"--device", "TEST", "--display", "3"})
	if err != nil || defaults.Display != 3 || defaults.codecsExplicit {
		t.Fatalf("defaults = %+v err=%v", defaults, err)
	}
	explicit, err := ParseOptions([]string{"--device", "TEST", "--display", "3", "--codecs", "h264,jpeg"})
	if err != nil || !explicit.codecsExplicit {
		t.Fatalf("explicit = %+v err=%v", explicit, err)
	}
	streaming := &fakeHello{caps: map[string]bool{"h264Stream": true}}
	if got, err := virtualCodecs(context.Background(), streaming, explicit); err != nil || !reflect.DeepEqual(got, []string{videoCodec, jpegCodec}) {
		t.Fatalf("streaming helper codecs = %v err=%v", got, err)
	}
	old := &fakeHello{caps: map[string]bool{}}
	if got, err := virtualCodecs(context.Background(), old, defaults); err != nil || !reflect.DeepEqual(got, []string{jpegCodec}) {
		t.Fatalf("old helper default codecs = %v err=%v", got, err)
	}
	var appError *apperr.Error
	if _, err := virtualCodecs(context.Background(), old, explicit); !errors.As(err, &appError) || appError.Code != apperr.CodeInvalidArgument {
		t.Fatalf("explicit h264 on old helper err = %v", err)
	}
	slow, _ := ParseOptions([]string{"--device", "TEST", "--display", "3", "--bit-rate", "100k"})
	if _, err := virtualCodecs(context.Background(), streaming, slow); !errors.As(err, &appError) || streaming.calls != 1 {
		t.Fatalf("out-of-range bit rate err = %v", err)
	}
	if _, err := ParseOptions([]string{"--device", "TEST", "--display", "-1"}); !errors.As(err, &appError) || appError.Code != apperr.CodeInvalidArgument {
		t.Fatalf("negative display err = %v", err)
	}
	primary, err := ParseOptions([]string{"--device", "TEST"})
	if err != nil || primary.Display != 0 || !reflect.DeepEqual(primary.codecs, []string{videoCodec, jpegCodec}) {
		t.Fatalf("primary defaults changed: %+v", primary)
	}
}

func TestBitsPerSecond(t *testing.T) {
	for value, want := range map[string]int{"4M": 4000000, "800k": 800000, "500000": 500000, "20M": 20000000} {
		if got, err := bitsPerSecond(value); err != nil || got != want {
			t.Fatalf("%s = %d err=%v", value, got, err)
		}
	}
	for _, value := range []string{"499999", "21M", "20001k", "100k"} {
		if _, err := bitsPerSecond(value); err == nil {
			t.Fatalf("%s accepted", value)
		}
	}
}

func TestVirtualSourceRequiresHelperOwnedDisplay(t *testing.T) {
	displays := &fakeDisplays{list: vdisplay.ListResult{Displays: []vdisplay.Screen{{DisplayID: 3, Width: 720, Height: 1280, DPI: 320}}}}
	source := virtualSource{displays: displays, serial: "TEST", id: 3}
	screen, err := source.probe(context.Background())
	if err != nil || screen != (adb.PrimaryDisplay{Width: 720, Height: 1280}) {
		t.Fatalf("probe = %+v err=%v", screen, err)
	}
	if _, err := source.capturePNG(context.Background(), screen); err != nil || !reflect.DeepEqual(displays.captured, []int{3}) {
		t.Fatalf("capture targets = %v err=%v", displays.captured, err)
	}
	displays.list.Displays = nil
	var appError *apperr.Error
	if _, err := source.probe(context.Background()); !errors.As(err, &appError) || appError.Code != apperr.CodeDisplayNotFound {
		t.Fatalf("closed display err = %v", err)
	}
}

func TestVirtualSourceNamesUnavailableDisplay(t *testing.T) {
	h := testHub(t, "--display", "3")
	h.source = virtualSource{displays: &fakeDisplays{}, serial: "TEST", id: 3}
	v := testViewer(h)
	h.suspendScreen()
	send(h, v, `{"type":"tap","x":1,"y":2}`, time.Now())
	if len(h.inputs) != 0 || !bytes.Contains(v.queue[len(v.queue)-1].data, []byte("virtual display is temporarily unavailable")) {
		t.Fatalf("unavailable virtual display message missing: %s", v.queue[len(v.queue)-1].data)
	}
}
