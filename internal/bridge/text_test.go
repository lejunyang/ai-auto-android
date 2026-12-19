package bridge

// 测试用途：验证按显示插入文本的参数校验、方法名与参数原样转发，以及缺少会话时不发起调用。

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

func TestServiceInsertTextSendsDisplayAndText(t *testing.T) {
	client := &fakeRPCClient{callResult: json.RawMessage(`{"mode":"insert"}`)}
	store := newMemoryStore()
	store.Save(validSessionAt("2026-07-18T00:15:00Z"))
	service := testService(&fakeForwarder{}, client, store)

	result, err := service.InsertText(context.Background(), "SERIAL", 3, "中文😀")
	if err != nil {
		t.Fatalf("InsertText() error = %v", err)
	}
	if string(result) != `{"mode":"insert"}` || client.lastMethod != "text.insert" {
		t.Fatalf("result=%s method=%q", result, client.lastMethod)
	}
	params, ok := client.lastParams.(map[string]any)
	if !ok || params["displayId"] != 3 || params["text"] != "中文😀" || len(params) != 2 {
		t.Fatalf("params = %#v", client.lastParams)
	}
}

func TestServiceInsertTextRejectsInvalidInputBeforeRPC(t *testing.T) {
	client := &fakeRPCClient{}
	store := newMemoryStore()
	store.Save(validSessionAt("2026-07-18T00:15:00Z"))
	service := testService(&fakeForwarder{}, client, store)
	for _, tc := range []struct {
		display int
		text    string
	}{{-1, "中"}, {3, ""}, {3, strings.Repeat("中", 3334)}} {
		_, err := service.InsertText(context.Background(), "SERIAL", tc.display, tc.text)
		assertBridgeErrorCode(t, err, apperr.CodeInvalidArgument)
	}
	if client.callCount != 0 {
		t.Fatalf("rpc calls = %d", client.callCount)
	}
}

func TestServiceInsertTextRequiresSession(t *testing.T) {
	client := &fakeRPCClient{}
	service := testService(&fakeForwarder{}, client, newMemoryStore())
	_, err := service.InsertText(context.Background(), "SERIAL", 3, "中")
	if err == nil || client.callCount != 0 {
		t.Fatalf("err=%v calls=%d", err, client.callCount)
	}
}
