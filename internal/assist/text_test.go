package assist

// 测试用途：验证虚拟屏非 ASCII 文字经 App Bridge 按屏插入、回执带 insert/replace，以及能力探测与失败提示。

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type fakeBridge struct {
	info    string
	infoErr error
	reply   string
	err     error
	calls   []string
	display int
}

func (f *fakeBridge) Info(context.Context, string) (json.RawMessage, error) {
	return json.RawMessage(f.info), f.infoErr
}

func (f *fakeBridge) InsertText(_ context.Context, _ string, display int, text string) (json.RawMessage, error) {
	f.calls = append(f.calls, text)
	f.display = display
	return json.RawMessage(f.reply), f.err
}

func lastControl(v *viewer) []byte {
	return v.queue[len(v.queue)-1].data
}

func TestVirtualDisplayUnicodeTextGoesThroughBridge(t *testing.T) {
	h := testHub(t)
	h.device.DisplayID = 3
	bridge := &fakeBridge{reply: `{"mode":"replace","packageName":"com.example.notes"}`}
	h.unicode = bridge
	v := testViewer(h)
	send(h, v, `{"type":"text","text":"你好😀"}`, time.Now())
	drain(h)
	if len(bridge.calls) != 1 || bridge.calls[0] != "你好😀" || bridge.display != 3 {
		t.Fatalf("calls=%v display=%d", bridge.calls, bridge.display)
	}
	got := lastControl(v)
	if !bytes.Contains(got, []byte(`"mode":"replace"`)) || !bytes.Contains(got, []byte(`"ok":true`)) || bytes.Contains(got, []byte("com.example")) {
		t.Fatalf("receipt = %s", got)
	}
}

func TestVirtualDisplayUnicodeTextFailureIsReported(t *testing.T) {
	h := testHub(t)
	h.device.DisplayID = 3
	h.unicode = &fakeBridge{err: apperr.New(apperr.CodeSelectorNotFound, "No input field has focus on the requested display", true, nil)}
	v := testViewer(h)
	send(h, v, `{"type":"text","text":"中"}`, time.Now())
	drain(h)
	got := lastControl(v)
	if !bytes.Contains(got, []byte(`"ok":false`)) || !bytes.Contains(got, []byte("No input field has focus")) {
		t.Fatalf("receipt = %s", got)
	}
}

func TestBridgeInsertsRequiresAvailableCapability(t *testing.T) {
	ok := &fakeBridge{info: `{"capabilities":[{"name":"ui.snapshot","available":true},{"name":"text.insert","available":true}]}`}
	if err := bridgeInserts(context.Background(), ok, "TEST"); err != nil {
		t.Fatal(err)
	}
	for _, f := range []*fakeBridge{
		{info: `{"capabilities":[{"name":"text.insert","available":false}]}`},
		{info: `{"capabilities":[]}`},
		{info: `not json`},
		{infoErr: errors.New("no session")},
	} {
		if bridgeInserts(context.Background(), f, "TEST") == nil {
			t.Fatalf("accepted %+v", f)
		}
	}
}

func TestTextHelpers(t *testing.T) {
	if !isASCII("hello world 123") || isASCII("中") || isASCII("é") {
		t.Fatal("isASCII")
	}
	if insertMode(json.RawMessage(`{"mode":"insert"}`)) != "insert" || insertMode(json.RawMessage(`{"mode":"x"}`)) != "unknown" {
		t.Fatal("insertMode")
	}
}
