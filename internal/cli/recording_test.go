package cli

// 测试用途：验证录制命令的设备和显示参数、Bridge 能力探测及旧版回放行为。

import (
	"context"
	"encoding/json"
	"os"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/bridge"
)

// 主屏 0 也要先探测能力；省略参数保留旧版失败报告的成功信封和退出码。
func TestRecordingReplayExplicitPrimaryChecksCapabilityAndFailure(t *testing.T) {
	const script = "123e4567-e89b-42d3-a456-426614174000"
	for _, tc := range []struct {
		flags       []string
		info        string
		exit, calls int
		code        string
	}{
		{nil, "[]", 0, 1, ""},
		{[]string{"--display", "0"}, "[]", apperr.ExitUnsupported, 1, "CAPABILITY_UNAVAILABLE"},
		{[]string{"--display=0"}, `[{"name":"recording.replay.displayId","available":true}]`, apperr.ExitDevice, 2, "ACTION_FAILED"},
	} {
		executor := &scriptedExecutor{}
		app, stdout := testApp(executor, "")
		rpc := &cliBridgeClient{callResult: json.RawMessage(`{
			"capabilities":` + tc.info + `,"scriptId":"` + script + `","succeeded":false,
			"steps":[{"stepId":"wait","status":"failed","errorCode":"CONDITION_TIMEOUT","message":"timeout"}]
		}`)}
		app.BridgeClient = rpc
		app.BridgeStore = &cliSessionStore{session: cliValidSession(), exists: true}
		args := []string{"recording", "replay", "--device", "SERIAL", "--script", script, "--json"}
		exit := app.Run(context.Background(), append(args, tc.flags...))
		if exit != tc.exit || rpc.callCount != tc.calls || len(executor.calls) != 0 {
			t.Fatalf("flags=%v exit=%d rpc=%d adb=%v out=%s", tc.flags, exit, rpc.callCount, executor.calls, stdout)
		}
		e := decodeEnvelope(t, stdout.Bytes())
		if tc.code == "" {
			if !e.OK || e.Data.(map[string]any)["succeeded"] != false {
				t.Fatalf("legacy report=%s", stdout)
			}
		} else if e.OK || e.Error.Code != tc.code || tc.calls == 2 && e.Error.Details["stepId"] != "wait" {
			t.Fatalf("flags=%v failure=%s", tc.flags, stdout)
		}
	}
}

func TestRecordingReplayDisplayForwardsPositiveID(t *testing.T) {
	app, stdout := testApp(&scriptedExecutor{}, "")
	automation := &actionCapturingAutomation{}
	app.Automation = automation
	args := []string{"recording", "replay", "--display", "7", "--device", "SERIAL", "--script", "123e4567-e89b-42d3-a456-426614174000", "--json"}
	if app.Run(context.Background(), args) != 0 || len(automation.replays) != 1 ||
		automation.replays[0].DisplayID == nil || *automation.replays[0].DisplayID != 7 {
		t.Fatalf("replays=%v out=%s", automation.replays, stdout)
	}
}

func TestRecordingReplayDisplayRejectsBadArguments(t *testing.T) {
	for _, flags := range [][]string{
		{"--display", "-1"}, {"--display=2147483648"}, {"--display", "7.5"},
		{"--display"}, {"--display="}, {"--display", "0", "--display=7"},
	} {
		app, stdout := testApp(&scriptedExecutor{}, "")
		automation := &actionCapturingAutomation{}
		app.Automation = automation
		args := []string{"recording", "replay", "--device", "SERIAL", "--script", "123e4567-e89b-42d3-a456-426614174000", "--json"}
		if app.Run(context.Background(), append(args, flags...)) != apperr.ExitArgument || len(automation.replays) != 0 {
			t.Fatalf("flags=%v rpc=%v out=%s", flags, automation.replays, stdout)
		}
	}
}

func TestRecordingListUsesStoredBridgeSessionAndParsesAppResponse(t *testing.T) {
	fixture, err := os.ReadFile("../bridge/testdata/recording-list-result.json")
	if err != nil {
		t.Fatalf("ReadFile() error = %v", err)
	}
	executor := &scriptedExecutor{}
	rpc := &cliBridgeClient{callResult: json.RawMessage(fixture)}
	store := &cliSessionStore{session: cliValidSession(), exists: true}
	app, stdout := testApp(executor, "")
	app.BridgeClient = rpc
	app.BridgeStore = store

	exitCode := app.Run(context.Background(), []string{
		"recording", "list",
		"--device", "SERIAL",
		"--json",
	})
	if exitCode != 0 {
		t.Fatalf("exit code = %d, output = %s", exitCode, stdout.String())
	}
	envelope := decodeEnvelope(t, stdout.Bytes())
	data := envelope.Data.(map[string]any)
	if data["device"] != "SERIAL" || data["count"] != float64(1) {
		t.Fatalf("data = %#v", data)
	}
	recordings := data["recordings"].([]any)
	recording := recordings[0].(map[string]any)
	if recording["name"] != "Save a note" || recording["stepCount"] != float64(3) {
		t.Fatalf("recording = %#v", recording)
	}
	if rpc.lastMethod != "recording.list" {
		t.Fatalf("method = %q", rpc.lastMethod)
	}
	if len(executor.calls) != 0 {
		t.Fatalf("unexpected ADB calls = %#v", executor.calls)
	}
}

func TestRecordingListRequiresExplicitDeviceBeforeBridgeCall(t *testing.T) {
	rpc := &cliBridgeClient{}
	app, _ := testApp(&scriptedExecutor{}, "")
	app.BridgeClient = rpc
	app.BridgeStore = &cliSessionStore{
		session: bridge.Session{},
		exists:  true,
	}

	if exitCode := app.Run(context.Background(), []string{
		"recording", "list", "--json",
	}); exitCode == 0 {
		t.Fatal("recording list without a device succeeded")
	}
	if rpc.callCount != 0 {
		t.Fatalf("RPC calls = %d, want none", rpc.callCount)
	}
}
