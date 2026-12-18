package vdisplay

// 功能用途：提供跟手触摸会话，保留一条到 displayd 的 forward，把按下、移动、抬起逐条送到指定虚拟屏。

import (
	"context"
	"errors"
	"sync"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

// Motion 是跟手触摸会话：forward 在会话内保留，免去每个事件重新握手的多次 adb 往返。
type Motion struct {
	client  *Client
	serial  string
	display int

	// MultiTouch 表示 helper 接受 pointerId，可以同时按下多根手指。
	MultiTouch bool

	mu     sync.Mutex
	state  adb.DisplaydState
	fwd    adb.Forward
	closed bool
}

type motionResult struct {
	DisplayID int    `json:"displayId"`
	Action    string `json:"action"`
	Injected  *bool  `json:"injected"`
}

// OpenMotion 校验 helper 身份、跟手能力与屏幕所有权；旧 helper 没有能力位时返回 UNSUPPORTED_API，调用方可回退。
func (c *Client) OpenMotion(ctx context.Context, serial string, id int) (*Motion, error) {
	if err := displayID(id); err != nil {
		return nil, err
	}
	state, fwd, hello, err := c.connect(ctx, serial)
	if err != nil {
		return nil, err
	}
	if !hello.Capabilities["motionInjection"] {
		return nil, errorsJoin(apperr.New(apperr.CodeUnsupportedAPI, "This displayd build has no live touch injection; restart it with a newer helper.", false, nil), c.removeForward(ctx, serial, fwd))
	}
	var list ListResult
	if _, err = c.wire(ctx, fwd.LocalPort, "display.list", nil, &list); err != nil {
		return nil, errorsJoin(err, c.removeForward(ctx, serial, fwd))
	}
	owned := false
	for _, screen := range list.Displays {
		owned = owned || screen.DisplayID == id
	}
	if !owned {
		return nil, errorsJoin(apperr.New(apperr.CodeDisplayNotFound, "Display is not owned by this helper.", false, nil), c.removeForward(ctx, serial, fwd))
	}
	return &Motion{client: c, serial: serial, display: id, state: state, fwd: fwd, MultiTouch: hello.Capabilities["multiTouch"]}, nil
}

// Send 注入一条触摸事件。每次按下前重新核对 helper 进程身份，防止 helper 重启后坐标落到抢占同名套接字的进程。
func (m *Motion) Send(ctx context.Context, action string, x, y int) error {
	return m.SendPointer(ctx, action, 0, x, y)
}

// SendPointer 注入指定手指的一条触摸事件；pointer 非 0 时要求 helper 声明 multiTouch。旧 helper 只收 0 号手指且不带 pointerId。
func (m *Motion) SendPointer(ctx context.Context, action string, pointer, x, y int) error {
	if pointer < 0 || pointer > 9 {
		return apperr.New(apperr.CodeInvalidArgument, "Touch pointer must be between 0 and 9.", false, nil)
	}
	if pointer > 0 && !m.MultiTouch {
		return apperr.New(apperr.CodeUnsupportedAPI, "This displayd build has no multi-touch; restart it with a newer helper.", false, nil)
	}
	switch action {
	case "down", "move", "up", "cancel":
	default:
		return apperr.New(apperr.CodeInvalidArgument, "Touch action must be down, move, up or cancel.", false, nil)
	}
	if x < 0 || y < 0 {
		return apperr.New(apperr.CodeInvalidArgument, "Touch coordinates must be non-negative pixels.", false, nil)
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return apperr.New(apperr.CodeDisplaydNotRunning, "Live touch session is closed.", false, nil)
	}
	if action == "down" {
		if err := m.client.sameHelper(ctx, m.serial, m.state); err != nil {
			return err
		}
	}
	params := map[string]any{"displayId": m.display, "action": action, "x": x, "y": y}
	if pointer > 0 {
		params["pointerId"] = pointer
	}
	var result motionResult
	if _, err := m.client.wire(ctx, m.fwd.LocalPort, "input.motion", params, &result); err != nil {
		return err
	}
	if result.DisplayID != m.display || result.Action != action || result.Injected == nil {
		return protocolError("Invalid live touch result.")
	}
	return nil
}

// Close 移除会话的 forward；重复调用是安全的。
func (m *Motion) Close(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.closed {
		return nil
	}
	m.closed = true
	return m.client.removeForward(ctx, m.serial, m.fwd)
}

func errorsJoin(err, cleanup error) error {
	if cleanup == nil {
		return err
	}
	return errors.Join(err, cleanup)
}
