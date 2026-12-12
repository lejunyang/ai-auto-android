package cli

// 测试用途：从命令入口验证启动公告只有一行、stdin 关闭退出和启动错误信封。

import (
	"context"
	"encoding/hex"
	"encoding/json"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/process"
)

func TestAssistAnnouncementAndEOF(t *testing.T) {
	executor := &scriptedExecutor{
		results: []process.Result{
			{Stdout: []byte("List of devices attached\nSERIAL\tdevice model:Pixel_8 transport_id:1\nOTHER\tdevice transport_id:2\n")},
			{Stdout: []byte("HARDWARE-SERIAL\n")},
			{Stdout: []byte("Display 123 (HWC display 0): port=1\n")},
			{Stdout: []byte("DisplayViewport{isActive=true, displayId=0, orientation=0, logicalFrame=Rect(0, 0 - 800, 1200)}")},
		},
		errors: []error{nil, nil, nil, nil},
	}
	app, out := testApp(executor, "")
	if exit := app.Run(context.Background(), []string{"assist", "--device", "SERIAL", "--until-stdin-closes", "--view-only"}); exit != 0 {
		t.Fatalf("exit=%d output=%s", exit, out)
	}
	var announce struct {
		URL, Websocket, Token, Source string
		ViewOnly                      bool `json:"view_only"`
		Codecs                        []string
		Device                        struct {
			Serial, Model           string
			Width, Height, Rotation int
		}
	}
	if err := json.Unmarshal(out.Bytes(), &announce); err != nil {
		t.Fatal(err)
	}
	for _, call := range executor.calls[1:] {
		assertCLICall(t, call[:4], "-s", "SERIAL", "-t", "1")
	}
	token, err := hex.DecodeString(announce.Token)
	if strings.Count(out.String(), "\n") != 1 || err != nil || len(token) < 16 ||
		!strings.HasPrefix(announce.Websocket, "ws://127.0.0.1:") || !strings.HasSuffix(announce.Websocket, "/ws?token="+announce.Token) ||
		announce.Source != "android" || !announce.ViewOnly || announce.Device.Serial != "SERIAL" ||
		announce.Device.Width != 800 || announce.Device.Height != 1200 || len(announce.Codecs) != 2 || announce.URL == "" {
		t.Fatalf("invalid announcement: %s", out)
	}
}

func TestAssistRejectsMissingDeviceAndNonLoopback(t *testing.T) {
	for _, args := range [][]string{{"assist"}, {"assist", "--device", "SERIAL", "--listen", "0.0.0.0:0"}} {
		executor := &scriptedExecutor{}
		app, out := testApp(executor, "")
		if code := app.Run(context.Background(), args); code != apperr.ExitArgument {
			t.Fatalf("exit=%d out=%s", code, out)
		}
		envelope := decodeEnvelope(t, out.Bytes())
		if envelope.Error.Code != apperr.CodeInvalidArgument || len(executor.calls) != 0 {
			t.Fatalf("unexpected startup: %+v", envelope)
		}
	}
}
