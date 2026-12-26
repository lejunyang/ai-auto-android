package bridge

// 功能用途：本文件编排 ADB forward、Bridge RPC 和本地短期会话的完整生命周期。

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/output"
	"github.com/lejunyang/ai-auto-android/internal/visual"
)

// Forwarder 提供绑定到明确设备的端口转发创建与清理。
type Forwarder interface {
	Forward(ctx context.Context, serial string, remotePort int) (adb.Forward, error)
	RemoveForward(ctx context.Context, serial string, localPort int) error
}

// RPCClient 提供建立会话及会话内 RPC 调用能力。
type RPCClient interface {
	Open(
		ctx context.Context,
		localPort int,
		pairingCode string,
		hostName string,
	) (HelloResult, SessionOpenResult, error)
	Call(
		ctx context.Context,
		localPort int,
		token string,
		method string,
		params any,
		result any,
	) error
}

// Service 确保远端会话、本地 token 文件和 ADB forward 同步创建与清理。
type Service struct {
	forwarder Forwarder
	client    RPCClient
	store     SessionStore
	now       func() time.Time
	hostName  func() (string, error)
}

// OpenResult 返回不含会话 token 的安全会话元数据。
type OpenResult struct {
	Device          string `json:"device"`
	LocalPort       int    `json:"localPort"`
	RemotePort      int    `json:"remotePort"`
	ExpiresAt       string `json:"expiresAt"`
	ProtocolVersion string `json:"protocolVersion"`
	ServerVersion   string `json:"serverVersion"`
}

// CloseResult 分别报告远端会话、本地转发和重复关闭的清理结果。
type CloseResult struct {
	Device         string `json:"device"`
	SessionClosed  bool   `json:"sessionClosed"`
	ForwardRemoved bool   `json:"forwardRemoved"`
	AlreadyClean   bool   `json:"alreadyClean,omitempty"`
}

// NewService 使用指定转发器、RPC 客户端和会话存储创建服务。
func NewService(forwarder Forwarder, client RPCClient, store SessionStore) *Service {
	return &Service{
		forwarder: forwarder,
		client:    client,
		store:     store,
		now:       time.Now,
		hostName:  os.Hostname,
	}
}

// Open 替换同设备旧会话，并在任一步失败时回收 token 和端口转发。
func (s *Service) Open(
	ctx context.Context,
	device string,
	pairingCode string,
) (OpenResult, error) {
	if existing, err := s.store.Load(device); err == nil {
		var closed SessionCloseResult
		_ = s.client.Call(
			ctx,
			existing.LocalPort,
			existing.Token,
			"session.close",
			map[string]any{},
			&closed,
		)
		if cleanupErr := s.cleanup(context.WithoutCancel(ctx), existing); cleanupErr != nil {
			return OpenResult{}, cleanupErr
		}
	} else if !isAuthRequired(err) {
		return OpenResult{}, err
	}

	forward, err := s.forwarder.Forward(ctx, device, AndroidBridgePort)
	if err != nil {
		return OpenResult{}, err
	}
	cleanupForward := true
	openedToken := ""
	defer func() {
		if cleanupForward {
			if openedToken != "" {
				closeContext, cancelClose := context.WithTimeout(
					context.WithoutCancel(ctx),
					3*time.Second,
				)
				var closed SessionCloseResult
				_ = s.client.Call(
					closeContext,
					forward.LocalPort,
					openedToken,
					"session.close",
					map[string]any{},
					&closed,
				)
				cancelClose()
			}
			cleanupContext, cancel := context.WithTimeout(
				context.WithoutCancel(ctx),
				5*time.Second,
			)
			defer cancel()
			_ = s.forwarder.RemoveForward(cleanupContext, device, forward.LocalPort)
		}
	}()

	hostName, err := s.hostName()
	if err != nil || hostName == "" {
		hostName = "aactl-desktop"
	}
	hello, opened, err := s.client.Open(
		ctx,
		forward.LocalPort,
		pairingCode,
		hostName,
	)
	if err != nil {
		return OpenResult{}, err
	}
	openedToken = opened.Token
	expiresAt, err := time.Parse(time.RFC3339Nano, opened.ExpiresAt)
	if err != nil {
		return OpenResult{}, protocolError("session expiration is invalid")
	}
	now := s.now()
	if !expiresAt.After(now) {
		return OpenResult{}, apperr.New(
			apperr.CodeAuthExpired,
			"The Android bridge returned an expired session.",
			false,
			nil,
		)
	}
	if expiresAt.After(now.Add((SessionTokenTTL + 5) * time.Second)) {
		return OpenResult{}, protocolError("session expiration exceeds the negotiated limit")
	}
	session := Session{
		Device:     device,
		LocalPort:  forward.LocalPort,
		RemotePort: forward.RemotePort,
		Token:      opened.Token,
		ExpiresAt:  expiresAt,
		OpenedAt:   now.UTC(),
		HostName:   hostName,
	}
	if err := s.store.Save(session); err != nil {
		return OpenResult{}, err
	}
	cleanupForward = false
	return OpenResult{
		Device:          device,
		LocalPort:       forward.LocalPort,
		RemotePort:      forward.RemotePort,
		ExpiresAt:       expiresAt.UTC().Format(time.RFC3339),
		ProtocolVersion: opened.ProtocolVersion,
		ServerVersion:   hello.ServerVersion,
	}, nil
}

// Info 读取当前 Bridge 会话可见的设备信息。
func (s *Service) Info(ctx context.Context, device string) (json.RawMessage, error) {
	return s.call(ctx, device, "device.info", map[string]any{})
}

// Snapshot 获取目标包和深度约束下的语义 UI 快照。
func (s *Service) Snapshot(
	ctx context.Context,
	device string,
	targetPackage string,
	maxDepth int,
) (json.RawMessage, error) {
	params := make(map[string]any)
	if targetPackage != "" {
		params["targetPackage"] = targetPackage
	}
	if maxDepth != 0 {
		params["maxDepth"] = maxDepth
	}
	return s.call(ctx, device, "ui.snapshot", params)
}

// Windows 枚举可见窗口，用于定位对话框、输入法、分屏与画中画里的节点。
//
// 与 Snapshot 只回活动窗口单根不同：那些界面在多数场景下不是活动窗口，
// 只看单根时它们的节点根本不在候选集合里。窗口数量由 App 侧有界限制。
func (s *Service) Windows(
	ctx context.Context,
	device string,
	targetPackage string,
	maxDepth int,
) (json.RawMessage, error) {
	params := make(map[string]any)
	if targetPackage != "" {
		params["targetPackage"] = targetPackage
	}
	if maxDepth != 0 {
		params["maxDepth"] = maxDepth
	}
	return s.call(ctx, device, "ui.windows", params)
}

// TransientMessages 读取已捕获的 Toast 与通知文本。
//
// 每条都带 eventTimeMs：没有时间戳就无法区分「这是刚才那次操作触发的」还是
// 「十分钟前遗留的」，缓冲本身就失去判断价值。
func (s *Service) TransientMessages(
	ctx context.Context,
	device string,
	toastsOnly bool,
) (json.RawMessage, error) {
	params := make(map[string]any)
	if toastsOnly {
		params["toastsOnly"] = true
	}
	return s.call(ctx, device, "ui.transientMessages", params)
}

// Foreground 读取当前活动界面的包名与窗口类名。
//
// 与 Snapshot 分开而不是让调用方自行裁剪快照：自愈判断只需要"现在在哪"这一个事实，
// 而完整快照在深层界面上可能有数千节点。App 侧对该方法只返回根节点的两个字段，
// 不会把可能含密码或验证码的子节点文本传回。
func (s *Service) Foreground(
	ctx context.Context,
	device string,
	targetPackage string,
) (json.RawMessage, error) {
	params := make(map[string]any)
	if targetPackage != "" {
		params["targetPackage"] = targetPackage
	}
	return s.call(ctx, device, "ui.foreground", params)
}

// Action 为语义动作加入幂等键后发送到当前 Bridge 会话。
func (s *Service) Action(
	ctx context.Context,
	device string,
	action json.RawMessage,
) (json.RawMessage, error) {
	return s.executeAction(ctx, device, action, nil)
}

// DisplayAction 对显式主屏也先探测能力，避免旧 App 忽略新字段而操作其它屏。
func (s *Service) DisplayAction(ctx context.Context, device string, displayID int, action json.RawMessage) (json.RawMessage, error) {
	if displayID < 0 || displayID > 2147483647 {
		return nil, apperr.New(apperr.CodeInvalidArgument, "Invalid display ID.", false, map[string]any{"field": "displayId"})
	}
	return s.executeAction(ctx, device, action, &displayID)
}

func (s *Service) executeAction(ctx context.Context, device string, action json.RawMessage, displayID *int) (json.RawMessage, error) {
	var actionObject map[string]any
	if err := json.Unmarshal(action, &actionObject); err != nil {
		return nil, apperr.Wrap(
			apperr.CodeInvalidArgument,
			"Action must be one JSON object.",
			false,
			err,
		)
	}
	params := map[string]any{"action": actionObject}
	if displayID != nil {
		const capability = "action.execute.displayId"
		available, err := s.capabilityAvailable(ctx, device, capability)
		if err != nil {
			return nil, err
		}
		if !available {
			return nil, apperr.New(apperr.CodeCapabilityMissing,
				"The Android app cannot target actions to a display; update it and enable its accessibility service.",
				false, map[string]any{"capability": capability})
		}
		params["displayId"] = *displayID
	}
	idempotencyKey, err := newRequestID()
	if err != nil {
		return nil, err
	}
	params["idempotencyKey"] = idempotencyKey
	return s.call(ctx, device, "action.execute", params)
}

// ExecuteAttestedVisualAction 发送一次不可重放的完整视觉 evidence，并清零图片输入。
func (s *Service) ExecuteAttestedVisualAction(
	ctx context.Context,
	request visual.AttestedActionPortRequest,
) (visual.AttestedActionPortResult, error) {
	defer clearBridgeBytes(request.PNGBytes)
	if adb.ValidateSerial(request.DeviceSerial) != nil ||
		adb.ValidatePackageName(request.TargetPackage) != nil ||
		request.Observation.ForegroundPackage != request.TargetPackage ||
		request.Candidate.ObservationID != request.Observation.ID {
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitNotCommitted,
			visual.CodeObservationInvalid,
			apperr.New(
				apperr.CodeInvalidArgument,
				"Attested visual action identity is invalid.",
				false,
				nil,
			),
		)
	}
	session, err := s.store.Load(request.DeviceSerial)
	if err != nil {
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitNotCommitted,
			visual.CodeActionNotAuthorized,
			err,
		)
	}
	if !s.now().Before(session.ExpiresAt) {
		_ = s.cleanup(context.WithoutCancel(ctx), session)
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitNotCommitted,
			visual.CodeActionNotAuthorized,
			apperr.New(
				apperr.CodeAuthExpired,
				"The local bridge session has expired. Run bridge open again.",
				false,
				map[string]any{"device": request.DeviceSerial},
			),
		)
	}
	encodedRequest, err := json.Marshal(request)
	if err != nil {
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitNotCommitted,
			visual.CodeObservationInvalid,
			err,
		)
	}
	defer clearBridgeBytes(encodedRequest)
	if len(encodedRequest) > MaxMessageBytes-4096 {
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitNotCommitted,
			visual.CodeImageBudgetExceeded,
			apperr.New(
				apperr.CodeMessageTooLarge,
				"Attested visual evidence exceeds the bridge request budget.",
				false,
				nil,
			),
		)
	}
	var result visual.AttestedActionPortResult
	err = s.client.Call(
		ctx,
		session.LocalPort,
		session.Token,
		"visual.action.execute",
		request,
		&result,
	)
	if err != nil {
		if isSessionAuthError(err) {
			_ = s.cleanup(context.WithoutCancel(ctx), session)
			return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
				visual.ActionCommitNotCommitted,
				visual.CodeActionNotAuthorized,
				err,
			)
		}
		return visual.AttestedActionPortResult{}, visual.NewAttestedActionPortError(
			visual.ActionCommitUnknown,
			visual.CodeActionCommitUnknown,
			err,
		)
	}
	return result, nil
}

// ListRecordings 列出当前 App Bridge 会话可见的录制摘要。
func (s *Service) ListRecordings(
	ctx context.Context,
	device string,
) (json.RawMessage, error) {
	return s.call(ctx, device, "recording.list", map[string]any{})
}

// Replay 为指定脚本回放加入幂等键并发送请求。
func (s *Service) Replay(
	ctx context.Context,
	device string,
	scriptID string,
) (json.RawMessage, error) {
	return s.replay(ctx, device, scriptID, nil)
}

// DisplayReplay 仅向声明支持本次定屏回放的 App 提交脚本，显式主屏同样需要协商。
func (s *Service) DisplayReplay(ctx context.Context, device string, displayID int, scriptID string) (json.RawMessage, error) {
	if displayID < 0 || displayID > 2147483647 {
		return nil, apperr.New(apperr.CodeInvalidArgument, "Invalid display ID.", false, map[string]any{"field": "displayId"})
	}
	const capability = "recording.replay.displayId"
	available, err := s.capabilityAvailable(ctx, device, capability)
	if err != nil {
		return nil, err
	}
	if !available {
		return nil, apperr.New(apperr.CodeCapabilityMissing,
			"The Android app cannot replay on a specific display. Update it and enable its accessibility service.",
			false, map[string]any{"capability": capability})
	}
	return s.replay(ctx, device, scriptID, &displayID)
}

func (s *Service) replay(ctx context.Context, device, scriptID string, displayID *int) (json.RawMessage, error) {
	idempotencyKey, err := newRequestID()
	if err != nil {
		return nil, err
	}
	params := map[string]any{"scriptId": scriptID, "idempotencyKey": idempotencyKey}
	if displayID != nil {
		params["displayId"] = *displayID
	}
	return s.call(ctx, device, "recording.replay", params)
}

// Close 关闭远端会话，并无条件尝试移除转发和本地 token。
func (s *Service) Close(ctx context.Context, device string) (CloseResult, error) {
	session, err := s.store.Load(device)
	if err != nil {
		if isAuthRequired(err) {
			return CloseResult{
				Device:         device,
				ForwardRemoved: true,
				AlreadyClean:   true,
			}, nil
		}
		return CloseResult{}, err
	}

	var closeResult SessionCloseResult
	rpcErr := s.client.Call(
		ctx,
		session.LocalPort,
		session.Token,
		"session.close",
		map[string]any{},
		&closeResult,
	)
	cleanupErr := s.cleanup(context.WithoutCancel(ctx), session)
	result := CloseResult{
		Device:         device,
		SessionClosed:  rpcErr == nil && closeResult.Closed,
		ForwardRemoved: cleanupErr == nil,
	}
	if rpcErr != nil {
		return result, rpcErr
	}
	if cleanupErr != nil {
		return result, cleanupErr
	}
	return result, nil
}

func (s *Service) call(
	ctx context.Context,
	device string,
	method string,
	params any,
) (json.RawMessage, error) {
	session, err := s.store.Load(device)
	if err != nil {
		return nil, err
	}
	if !s.now().Before(session.ExpiresAt) {
		_ = s.cleanup(context.WithoutCancel(ctx), session)
		return nil, apperr.New(
			apperr.CodeAuthExpired,
			"The local bridge session has expired. Run bridge open again.",
			false,
			map[string]any{"device": device},
		)
	}
	var result json.RawMessage
	if err := s.client.Call(
		ctx,
		session.LocalPort,
		session.Token,
		method,
		params,
		&result,
	); err != nil {
		if isSessionAuthError(err) {
			_ = s.cleanup(context.WithoutCancel(ctx), session)
		}
		return nil, err
	}
	return result, nil
}

func (s *Service) cleanup(ctx context.Context, session Session) error {
	// 先删除本地 token，失败时保留仍可重试的 forward；token 删除成功后不再恢复。
	if err := s.store.Delete(session.Device); err != nil {
		return err
	}
	cleanupContext, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	return s.forwarder.RemoveForward(
		cleanupContext,
		session.Device,
		session.LocalPort,
	)
}

func isAuthRequired(err error) bool {
	var appError *apperr.Error
	return errors.As(err, &appError) && appError.Code == apperr.CodeAuthRequired
}

func isSessionAuthError(err error) bool {
	var appError *apperr.Error
	if !errors.As(err, &appError) {
		return false
	}
	return appError.Code == apperr.CodeAuthInvalid ||
		appError.Code == apperr.CodeAuthExpired
}

func newRequestID() (string, error) {
	value, err := output.RequestID()
	if err != nil {
		return "", apperr.Wrap(
			apperr.CodeInternal,
			"Could not generate an idempotency key.",
			false,
			err,
		)
	}
	return value, nil
}

// DisplaySnapshot 读取 displayID 指定显示上白名单窗口的语义快照。
//
// 先用 device.info 确认 App 声明了 ui.snapshot.displayId：旧 App 会把未知的 displayId 参数当作
// 参数错误拒绝，提前探测才能把它报成「能力缺失、请更新 App」，而不是让调用方去猜参数哪里写错了。
// 永不退回主屏快照。
func (s *Service) DisplaySnapshot(
	ctx context.Context,
	device string,
	displayID int,
	maxDepth int,
) (json.RawMessage, error) {
	if displayID < 0 {
		return nil, apperr.New(apperr.CodeInvalidArgument, "Display id must not be negative.", false, map[string]any{"field": "displayId"})
	}
	if maxDepth < 1 || maxDepth > 100 {
		return nil, apperr.New(apperr.CodeInvalidArgument, "maxDepth must be between 1 and 100.", false, map[string]any{"field": "maxDepth"})
	}
	available, err := s.capabilityAvailable(ctx, device, "ui.snapshot.displayId")
	if err != nil {
		return nil, err
	}
	if !available {
		return nil, apperr.New(
			apperr.CodeCapabilityMissing,
			"The Android app cannot read a given display; update it and enable its accessibility service.",
			false,
			map[string]any{"capability": "ui.snapshot.displayId"},
		)
	}
	return s.call(ctx, device, "ui.snapshot", map[string]any{"displayId": displayID, "maxDepth": maxDepth})
}

// capabilityAvailable 读取 device.info 中指定能力的 available 标志；没有该能力视为不可用。
func (s *Service) capabilityAvailable(ctx context.Context, device, name string) (bool, error) {
	raw, err := s.Info(ctx, device)
	if err != nil {
		return false, err
	}
	var info struct {
		Capabilities []struct {
			Name      string `json:"name"`
			Available bool   `json:"available"`
		} `json:"capabilities"`
	}
	if json.Unmarshal(raw, &info) != nil {
		return false, apperr.New(apperr.CodeProtocol, "The bridge returned unreadable device info.", false, nil)
	}
	for _, capability := range info.Capabilities {
		if capability.Name == name {
			return capability.Available, nil
		}
	}
	return false, nil
}
