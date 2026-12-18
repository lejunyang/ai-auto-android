package vdisplay

// 测试用途：验证跟手触摸会话只握手一次、保留 forward、按下前复核 helper 身份，并在能力或所有权缺失时清理退出。

import (
	"bufio"
	"context"
	"encoding/json"
	"net"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

const motionHello = `{"id":1,"ok":true,"result":{"protocolVersion":2,"apiLevel":35,"supported":true,"capabilities":{"binaryPng":true,"credentialLockGuard":true,"virtualDisplay":true,"groupAwakeQuery":true,"focusIsolation":true,"motionInjection":true},"limits":{"maxMessageBytes":16384,"maxFrameBytes":16777216,"maxDisplays":2,"minDimension":128,"maxDimension":2048,"minDpi":72,"maxDpi":640}}}` + "\n"

// scripted 按方法回包，并记录每个请求，方便核对握手次数和触摸字段。
func scripted(t *testing.T, hello string, displays string) (*Client, *fakeHost, *[]map[string]any) {
	t.Helper()
	c, h := fakeClient(t, nil)
	var requests []map[string]any
	c.dial = func(context.Context, string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			line, _ := bufio.NewReader(b).ReadBytes('\n')
			var req map[string]any
			_ = json.Unmarshal(line, &req)
			requests = append(requests, req)
			reply := hello
			switch req["method"] {
			case "display.list":
				reply = `{"id":1,"ok":true,"result":{"displays":` + displays + `}}` + "\n"
			case "input.motion":
				reply = `{"id":1,"ok":true,"result":{"displayId":7,"action":"` + req["action"].(string) + `","injected":true}}` + "\n"
			}
			_, _ = b.Write([]byte(reply))
		}()
		return a, nil
	}
	return c, h, &requests
}

const ownedSeven = `[{"displayId":7,"width":720,"height":1280,"dpi":240,"focus":"isolated","focusIsolated":true}]`

func TestMotionKeepsForwardAndSendsGesture(t *testing.T) {
	c, h, requests := scripted(t, motionHello, ownedSeven)
	ctx := context.Background()
	m, err := c.OpenMotion(ctx, "SERIAL", 7)
	if err != nil {
		t.Fatal(err)
	}
	for _, step := range []struct {
		action string
		x, y   int
	}{{"down", 10, 20}, {"move", 30, 40}, {"up", 30, 40}} {
		if err := m.Send(ctx, step.action, step.x, step.y); err != nil {
			t.Fatal(step.action, err)
		}
	}
	if h.forwarded != 1 || h.removed != 0 {
		t.Fatalf("forward reused: %+v", h)
	}
	last := (*requests)[len(*requests)-1]
	if last["method"] != "input.motion" || last["action"] != "up" || last["displayId"] != float64(7) || last["x"] != float64(30) || len(last) != 6 {
		t.Fatalf("wire: %v", last)
	}
	if len(*requests) != 5 {
		t.Fatalf("hello and list once, then three events: %d", len(*requests))
	}
	if err := m.Close(ctx); err != nil || h.removed != 1 {
		t.Fatal("close", err, h)
	}
	_ = m.Close(ctx)
	if h.removed != 1 {
		t.Fatal("close is idempotent")
	}
	requireCode(t, m.Send(ctx, "down", 1, 1), apperr.CodeDisplaydNotRunning)
}

func TestMotionDownRechecksHelperIdentity(t *testing.T) {
	c, h, _ := scripted(t, motionHello, ownedSeven)
	ctx := context.Background()
	m, err := c.OpenMotion(ctx, "SERIAL", 7)
	if err != nil {
		t.Fatal(err)
	}
	h.state.PID = 43
	requireCode(t, m.Send(ctx, "down", 1, 1), apperr.CodeDisplaydIdentity)
	// 移动不额外查询进程，延迟只来自转发本身。
	if err := m.Send(ctx, "move", 1, 1); err != nil {
		t.Fatal(err)
	}
}

func TestMotionRequiresCapabilityAndOwnership(t *testing.T) {
	old := strings.Replace(motionHello, `,"motionInjection":true`, "", 1)
	c, h, _ := scripted(t, old, ownedSeven)
	_, err := c.OpenMotion(context.Background(), "SERIAL", 7)
	requireCode(t, err, apperr.CodeUnsupportedAPI)
	if h.removed != 1 {
		t.Fatal("forward kept after missing capability", h)
	}
	c, h, _ = scripted(t, motionHello, `[]`)
	_, err = c.OpenMotion(context.Background(), "SERIAL", 7)
	requireCode(t, err, apperr.CodeDisplayNotFound)
	if h.removed != 1 {
		t.Fatal("forward kept after foreign display", h)
	}
	_, err = c.OpenMotion(context.Background(), "SERIAL", 0)
	requireCode(t, err, apperr.CodeDisplayNotFound)
	m := &Motion{client: c, serial: "SERIAL", display: 7}
	requireCode(t, m.Send(context.Background(), "hover", 1, 1), apperr.CodeInvalidArgument)
	requireCode(t, m.Send(context.Background(), "down", -1, 1), apperr.CodeInvalidArgument)
}

// 多指：helper 声明 multiTouch 时 1 号手指带 pointerId；0 号手指不带，保持旧 helper 兼容；没有能力时拒绝 1 号手指。
func TestMotionSecondPointerNeedsMultiTouch(t *testing.T) {
	multi := strings.Replace(motionHello, `"motionInjection":true`, `"motionInjection":true,"multiTouch":true`, 1)
	c, _, requests := scripted(t, multi, ownedSeven)
	ctx := context.Background()
	m, err := c.OpenMotion(ctx, "SERIAL", 7)
	if err != nil || !m.MultiTouch {
		t.Fatal(err, m)
	}
	if err := m.SendPointer(ctx, "down", 0, 1, 1); err != nil {
		t.Fatal(err)
	}
	if _, ok := (*requests)[len(*requests)-1]["pointerId"]; ok {
		t.Fatal("pointer 0 must not send pointerId")
	}
	if err := m.SendPointer(ctx, "down", 1, 5, 6); err != nil {
		t.Fatal(err)
	}
	if got := (*requests)[len(*requests)-1]["pointerId"]; got != float64(1) {
		t.Fatalf("pointerId = %v", got)
	}
	requireCode(t, m.SendPointer(ctx, "move", 10, 1, 1), apperr.CodeInvalidArgument)

	single, _, _ := scripted(t, motionHello, ownedSeven)
	old, err := single.OpenMotion(ctx, "SERIAL", 7)
	if err != nil || old.MultiTouch {
		t.Fatal(err)
	}
	requireCode(t, old.SendPointer(ctx, "down", 1, 1, 1), apperr.CodeUnsupportedAPI)
}
