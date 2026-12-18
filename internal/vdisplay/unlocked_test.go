package vdisplay

// 测试用途：验证锁屏挂机屏只在 helper 声明 unlockedDisplay 时创建，请求带 whenLocked=allow，且核对返回的锁屏状态。

import (
	"bufio"
	"context"
	"encoding/json"
	"net"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

func unlockedClient(t *testing.T, hello, created string) (*Client, *[]map[string]any) {
	t.Helper()
	c, _ := fakeClient(t, nil)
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
			if req["method"] == "display.create" {
				reply = `{"id":1,"ok":true,"result":` + created + `}` + "\n"
			}
			_, _ = b.Write([]byte(reply))
		}()
		return a, nil
	}
	return c, &requests
}

func TestCreateUnlockedSendsAllowAndChecksResult(t *testing.T) {
	hello := strings.Replace(motionHello, `"motionInjection":true`, `"motionInjection":true,"unlockedDisplay":true`, 1)
	c, requests := unlockedClient(t, hello, `{"displayId":5,"width":720,"height":1280,"dpi":240,"focus":"isolated","focusIsolated":true,"whenLocked":"allow"}`)
	screen, err := c.CreateUnlocked(context.Background(), "SERIAL", 720, 1280, 240, "")
	if err != nil || screen.DisplayID != 5 || screen.WhenLocked != "allow" {
		t.Fatalf("screen=%+v err=%v", screen, err)
	}
	last := (*requests)[len(*requests)-1]
	if last["method"] != "display.create" || last["whenLocked"] != "allow" {
		t.Fatalf("request = %v", last)
	}

	wrong, _ := unlockedClient(t, hello, `{"displayId":5,"width":720,"height":1280,"dpi":240,"focus":"isolated","focusIsolated":true,"whenLocked":"pause"}`)
	if _, err := wrong.CreateUnlocked(context.Background(), "SERIAL", 720, 1280, 240, ""); apperr.Protocol(err).Code != apperr.CodeProtocol {
		t.Fatalf("err = %v", err)
	}
}

func TestCreateUnlockedRequiresCapability(t *testing.T) {
	c, requests := unlockedClient(t, motionHello, `{}`)
	_, err := c.CreateUnlocked(context.Background(), "SERIAL", 720, 1280, 240, "")
	requireCode(t, err, apperr.CodeUnsupportedAPI)
	for _, req := range *requests {
		if req["method"] == "display.create" {
			t.Fatal("created without capability")
		}
	}
	requireCode(t, func() error { _, e := c.CreateUnlocked(context.Background(), "SERIAL", 10, 10, 240, ""); return e }(), apperr.CodeInvalidArgument)
}
