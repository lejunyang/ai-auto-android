package vdisplay

// 测试用途：验证推流请求字段、流头校验、字节流透传、关键帧请求字节与关闭时的 forward 清理。

import (
	"bufio"
	"context"
	"encoding/json"
	"io"
	"net"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

const streamHello = `{"id":1,"ok":true,"result":{"protocolVersion":2,"apiLevel":35,"supported":true,"capabilities":{"binaryPng":true,"credentialLockGuard":true,"virtualDisplay":true,"groupAwakeQuery":true,"focusIsolation":true,"h264Stream":true},"limits":{"maxMessageBytes":16384,"maxFrameBytes":16777216,"maxDisplays":2,"minDimension":128,"maxDimension":2048,"minDpi":72,"maxDpi":640}}}` + "\n"

func streamServer(t *testing.T, hello, header string, keys chan<- byte) (*Client, *fakeHost, chan map[string]any) {
	t.Helper()
	c, h := fakeClient(t, nil)
	requests := make(chan map[string]any, 4)
	c.dial = func(context.Context, string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			reader := bufio.NewReader(b)
			line, _ := reader.ReadBytes('\n')
			var req map[string]any
			_ = json.Unmarshal(line, &req)
			requests <- req
			if req["method"] == "hello" {
				_, _ = b.Write([]byte(hello))
				return
			}
			_, _ = b.Write([]byte(header))
			_, _ = b.Write([]byte{0, 0, 0, 1, 0x67, 1, 2, 3})
			if one, err := reader.ReadByte(); err == nil {
				keys <- one
			}
		}()
		return a, nil
	}
	return c, h, requests
}

func TestStreamPassesAnnexBAndKeyRequests(t *testing.T) {
	keys := make(chan byte, 1)
	header := `{"id":1,"ok":true,"result":{"displayId":7,"width":720,"height":1280,"codec":"h264","format":"annexb"}}` + "\n"
	c, h, requests := streamServer(t, streamHello, header, keys)
	s, err := c.OpenStream(context.Background(), "SERIAL", 7, 4000000)
	if err != nil {
		t.Fatal(err)
	}
	<-requests
	if req := <-requests; req["method"] != "display.stream" || req["bitRate"] != float64(4000000) || req["displayId"] != float64(7) || len(req) != 4 {
		t.Fatalf("request = %v", req)
	}
	if s.Width != 720 || s.Height != 1280 {
		t.Fatalf("size = %dx%d", s.Width, s.Height)
	}
	buf := make([]byte, 8)
	if _, err := io.ReadFull(s, buf); err != nil || buf[4] != 0x67 {
		t.Fatalf("stream bytes = %v %v", buf, err)
	}
	if err := s.RequestKey(); err != nil || <-keys != 'k' {
		t.Fatal("key request", err)
	}
	if err := s.Close(); err != nil || h.removed != 1 {
		t.Fatal("close", err, h)
	}
	_ = s.Close()
	if h.removed != 1 || s.RequestKey() == nil {
		t.Fatal("close must be idempotent and stop key requests")
	}
}

func TestStreamRejectsOldHelperBadHeaderAndErrors(t *testing.T) {
	ok := `{"id":1,"ok":true,"result":{"displayId":7,"width":720,"height":1280,"codec":"h264","format":"annexb"}}` + "\n"
	for _, tc := range []struct {
		hello, header, code string
	}{
		{strings.Replace(streamHello, `,"h264Stream":true`, "", 1), ok, apperr.CodeUnsupportedAPI},
		{streamHello, strings.Replace(ok, `"width":720`, `"width":721`, 1), apperr.CodeProtocol},
		{streamHello, strings.Replace(ok, `"displayId":7`, `"displayId":8`, 1), apperr.CodeProtocol},
		{streamHello, `{"id":1,"ok":false,"error":{"code":"ENCODER_UNAVAILABLE","message":"no encoder"}}` + "\n", "ENCODER_UNAVAILABLE"},
		{streamHello, `{"id":1,"ok":false,"error":{"code":"DEVICE_LOCKED","message":"locked"}}` + "\n", apperr.CodeDeviceLocked},
	} {
		c, h, _ := streamServer(t, tc.hello, tc.header, make(chan byte, 1))
		_, err := c.OpenStream(context.Background(), "SERIAL", 7, 4000000)
		requireCode(t, err, tc.code)
		if h.removed != 1 {
			t.Fatalf("forward kept after %s: %+v", tc.code, h)
		}
	}
	c, h := fakeClient(t, nil)
	_, err := c.OpenStream(context.Background(), "SERIAL", 7, 100)
	requireCode(t, err, apperr.CodeInvalidArgument)
	if h.forwarded != 0 {
		t.Fatal("invalid bit rate reached the device")
	}
}
