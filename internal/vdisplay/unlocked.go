package vdisplay

// 功能用途：提供操作员显式开启的锁屏挂机虚拟屏创建入口，只接受声明 unlockedDisplay 能力的 helper，并核对创建结果。

import (
	"context"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

// CreateUnlocked 创建手机锁屏时仍可被电脑操作的虚拟屏。helper 在主人下次解锁后自动关闭该屏，并在手机上发通知。
// 只供 CLI 使用；MCP 不暴露此入口。
func (c *Client) CreateUnlocked(ctx context.Context, serial string, width, height, dpi int, focus string) (Screen, error) {
	focus, err := NormalizeFocus(focus)
	if err != nil {
		return Screen{}, err
	}
	if !dimensions(width, height, dpi) {
		return Screen{}, apperr.New(apperr.CodeInvalidArgument, "width/height must be 128..2048, dpi 72..640.", false, nil)
	}
	hello, err := c.Hello(ctx, serial)
	if err != nil {
		return Screen{}, err
	}
	if !hello.Capabilities["unlockedDisplay"] {
		return Screen{}, apperr.New(apperr.CodeUnsupportedAPI, "This helper cannot keep displays usable while locked; it needs API 34+ and a restart with aactl display start --virtual-camera.", false, nil)
	}
	var r Screen
	_, err = c.call(ctx, serial, "display.create", map[string]any{"width": width, "height": height, "dpi": dpi, "focus": focus, "whenLocked": "allow"}, &r)
	if err == nil && (r.DisplayID <= 0 || r.Width != width || r.Height != height || r.DPI != dpi || r.Focus != focus || r.WhenLocked != "allow") {
		err = protocolError("Invalid unlocked display result.")
	}
	return r, err
}
