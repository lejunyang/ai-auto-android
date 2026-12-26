package bridge

// 测试用途：防止旧 App 忽略显示参数误点主屏，并固定传统请求除随机幂等键以外的字节。

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

func TestBridgeDisplayActionCapabilityAndLegacyWire(t *testing.T) {
	ctx := context.Background()
	action := json.RawMessage(`{"type":"ui.click","params":{}}`)
	for _, app := range []struct {
		info      string
		supported bool
	}{
		{`{"capabilities":[{"name":"ui.snapshot.displayId","available":true}]}`, false},
		{`{"capabilities":[{"name":"action.execute.displayId","available":false}]}`, false},
		{`{"capabilities":[{"name":"action.execute.displayId","available":true}]}`, true},
	} {
		store := newMemoryStore()
		store.Save(validSessionAt("2026-07-18T00:15:00Z"))
		client := &fakeRPCClient{results: map[string]json.RawMessage{"device.info": json.RawMessage(app.info)}}
		s := testService(&fakeForwarder{}, client, store)
		if _, err := s.Action(ctx, "SERIAL", action); err != nil {
			t.Fatal(err)
		}
		params := client.lastParams.(map[string]any)
		key := params["idempotencyKey"].(string)
		wire, err := json.Marshal(params)
		if err != nil || client.callCount != 1 || key == "" || string(wire) != `{"action":{"params":{},"type":"ui.click"},"idempotencyKey":"`+key+`"}` {
			t.Fatalf("legacy %s calls=%d err=%v", wire, client.callCount, err)
		}
		for _, id := range []int{0, 7} {
			client.callCount = 0
			_, err := s.DisplayAction(ctx, "SERIAL", id, action)
			if !app.supported {
				assertBridgeErrorCode(t, err, apperr.CodeCapabilityMissing)
				if client.callCount != 1 || client.lastMethod != "device.info" {
					t.Fatalf("old app received an action: %q (%d)", client.lastMethod, client.callCount)
				}
				continue
			}
			params = client.lastParams.(map[string]any)
			if err != nil || client.callCount != 2 || client.lastMethod != "action.execute" || len(params) != 3 ||
				params["displayId"] != id || params["action"] == nil || params["idempotencyKey"] == nil || params["idempotencyKey"] == key {
				t.Fatalf("calls=%d params=%v err=%v", client.callCount, params, err)
			}
		}
	}
}
