package assist

// 测试用途：验证虚拟屏参数只协商 JPEG、helper 所有权校验不回退主屏，以及提示文字随画面来源变化。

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

func (f *fakeDisplays) Capture(_ context.Context, _ string, id int) (adb.Screenshot, error) {
	f.captured = append(f.captured, id)
	return adb.Screenshot{SHA256: "frame"}, nil
}

func TestDisplayOptionRestrictsCodecs(t *testing.T) {
	options, err := ParseOptions([]string{"--device", "TEST", "--display", "3"})
	if err != nil || options.Display != 3 || !reflect.DeepEqual(options.codecs, []string{jpegCodec}) {
		t.Fatalf("default virtual codecs = %v err=%v", options.codecs, err)
	}
	if options, err = ParseOptions([]string{"--device", "TEST", "--display", "3", "--codecs", "jpeg"}); err != nil || options.Display != 3 {
		t.Fatalf("explicit jpeg rejected: %v", err)
	}
	for _, args := range [][]string{
		{"--device", "TEST", "--display", "3", "--codecs", "h264,jpeg"},
		{"--device", "TEST", "--display", "-1"},
	} {
		var appError *apperr.Error
		if _, err := ParseOptions(args); !errors.As(err, &appError) || appError.Code != apperr.CodeInvalidArgument {
			t.Fatalf("args %v err = %v", args, err)
		}
	}
	primary, err := ParseOptions([]string{"--device", "TEST"})
	if err != nil || primary.Display != 0 || !reflect.DeepEqual(primary.codecs, []string{videoCodec, jpegCodec}) {
		t.Fatalf("primary defaults changed: %+v", primary)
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
