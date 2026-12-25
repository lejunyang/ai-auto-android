package bridge

// 测试用途：验证按显示读语义快照先探测 App 能力、旧 App 报能力缺失且不发快照请求、参数原样转发与校验。

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

func TestServiceDisplaySnapshotProbesCapabilityThenCalls(t *testing.T) {
	client := &fakeRPCClient{results: map[string]json.RawMessage{
		"device.info": json.RawMessage(`{"capabilities":[{"name":"ui.snapshot.displayId","available":true}]}`),
		"ui.snapshot": json.RawMessage(`{"displayId":4,"windows":[],"maxDepth":5}`),
	}}
	store := newMemoryStore()
	store.Save(validSessionAt("2026-07-18T00:15:00Z"))
	service := testService(&fakeForwarder{}, client, store)

	result, err := service.DisplaySnapshot(context.Background(), "SERIAL", 4, 5)
	if err != nil {
		t.Fatalf("DisplaySnapshot() error = %v", err)
	}
	if string(result) != `{"displayId":4,"windows":[],"maxDepth":5}` || client.lastMethod != "ui.snapshot" || client.callCount != 2 {
		t.Fatalf("result=%s method=%q calls=%d", result, client.lastMethod, client.callCount)
	}
	params, ok := client.lastParams.(map[string]any)
	if !ok || params["displayId"] != 4 || params["maxDepth"] != 5 || len(params) != 2 {
		t.Fatalf("params = %#v", client.lastParams)
	}
}

func TestServiceDisplaySnapshotReportsOldAppAsCapabilityMissing(t *testing.T) {
	for _, info := range []string{
		`{"capabilities":[{"name":"ui.snapshot","available":true}]}`,
		`{"capabilities":[{"name":"ui.snapshot.displayId","available":false}]}`,
	} {
		client := &fakeRPCClient{results: map[string]json.RawMessage{"device.info": json.RawMessage(info)}}
		store := newMemoryStore()
		store.Save(validSessionAt("2026-07-18T00:15:00Z"))
		service := testService(&fakeForwarder{}, client, store)

		_, err := service.DisplaySnapshot(context.Background(), "SERIAL", 4, 5)
		assertBridgeErrorCode(t, err, apperr.CodeCapabilityMissing)
		if client.lastMethod != "device.info" || client.callCount != 1 {
			t.Fatalf("info=%s method=%q calls=%d", info, client.lastMethod, client.callCount)
		}
	}
}

func TestServiceDisplaySnapshotRejectsInvalidInputBeforeRPC(t *testing.T) {
	client := &fakeRPCClient{}
	store := newMemoryStore()
	store.Save(validSessionAt("2026-07-18T00:15:00Z"))
	service := testService(&fakeForwarder{}, client, store)
	for _, tc := range []struct{ display, depth int }{{-1, 5}, {4, 0}, {4, 101}} {
		_, err := service.DisplaySnapshot(context.Background(), "SERIAL", tc.display, tc.depth)
		assertBridgeErrorCode(t, err, apperr.CodeInvalidArgument)
	}
	if client.callCount != 0 {
		t.Fatalf("rpc calls = %d", client.callCount)
	}
}
