package bridge

// 测试用途：固定不带显示参数的回放请求字节，防止旧 App 在不认识显示参数时直接回放。

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/protocol"
)

func TestBridgeDisplayReplayRecognizesMissingCapabilityResponse(t *testing.T) {
	request := Request{ID: "rpc", RequestID: "request", Method: "recording.replay", ProtocolVersion: ProtocolVersion}
	response := Response{
		JSONRPC: "2.0", ID: request.ID, RequestID: request.RequestID, ProtocolVersion: ProtocolVersion,
		Error: &RPCError{Code: -32001, Message: "missing", Data: &protocol.Error{Code: "CAPABILITY_UNAVAILABLE", Message: "missing"}},
	}
	if err := ValidateResponse(response, request); err != nil {
		t.Fatal(err)
	}
	assertBridgeErrorCode(t, response.DecodeResult(nil), apperr.CodeCapabilityMissing)
}

func TestBridgeDisplayReplayCapabilityAndLegacyWire(t *testing.T) {
	ctx := context.Background()
	const script = "123e4567-e89b-42d3-a456-426614174000"
	store := newMemoryStore()
	store.Save(validSessionAt("2026-07-18T00:15:00Z"))
	rpc := &fakeRPCClient{results: map[string]json.RawMessage{}}
	s := testService(&fakeForwarder{}, rpc, store)
	if _, err := s.Replay(ctx, "SERIAL", script); err != nil {
		t.Fatal(err)
	}
	params := rpc.lastParams.(map[string]any)
	key := params["idempotencyKey"].(string)
	wire, err := json.Marshal(params)
	if err != nil || rpc.callCount != 1 || rpc.lastMethod != "recording.replay" || key == "" ||
		string(wire) != `{"idempotencyKey":"`+key+`","scriptId":"`+script+`"}` {
		t.Fatalf("legacy wire=%s calls=%d err=%v", wire, rpc.callCount, err)
	}
	rpc.callCount = 0
	if _, err := s.DisplayReplay(ctx, "SERIAL", -1, script); apperr.Protocol(err).Code != apperr.CodeInvalidArgument || rpc.callCount != 0 {
		t.Fatalf("invalid display submitted: calls=%d err=%v", rpc.callCount, err)
	}
	for _, app := range []struct {
		info      string
		supported bool
	}{
		{`{"capabilities":[{"name":"action.execute.displayId","available":true}]}`, false},
		{`{"capabilities":[{"name":"recording.replay.displayId","available":false}]}`, false},
		{`{"capabilities":[{"name":"recording.replay.displayId","available":true}]}`, true},
	} {
		rpc.results["device.info"] = json.RawMessage(app.info)
		for _, id := range []int{0, 7} {
			rpc.callCount = 0
			_, err := s.DisplayReplay(ctx, "SERIAL", id, script)
			if !app.supported {
				assertBridgeErrorCode(t, err, apperr.CodeCapabilityMissing)
				if rpc.callCount != 1 || rpc.lastMethod != "device.info" {
					t.Fatalf("unsupported replay received: method=%s calls=%d", rpc.lastMethod, rpc.callCount)
				}
				continue
			}
			params = rpc.lastParams.(map[string]any)
			newKey, _ := params["idempotencyKey"].(string)
			if err != nil || rpc.callCount != 2 || rpc.lastMethod != "recording.replay" || len(params) != 3 ||
				params["displayId"] != id || params["scriptId"] != script || newKey == "" || newKey == key {
				t.Fatalf("calls=%d params=%v err=%v", rpc.callCount, params, err)
			}
			key = newKey
		}
	}
}
