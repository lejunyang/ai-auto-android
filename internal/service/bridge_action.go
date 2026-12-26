package service

// 功能用途：在 CLI 和 MCP 提交语义动作前校验显示归属与界面代号，返回前再次检查目标。

import (
	"context"
	"encoding/json"

	"github.com/lejunyang/ai-auto-android/internal/adb"
)

// BridgeActionOptions 是动作对象之外的调用条件。代号只在电脑侧核对，不进入 Bridge 请求。
type BridgeActionOptions struct {
	DisplayID        *int   `json:"displayId,omitempty"`
	ExpectGeneration string `json:"expectGeneration,omitempty"`
}

// 扩展接口独立于旧 Automation，不能向不理解条件的后端传递有条件动作。
type guardedBridgeAutomation interface {
	ExecuteGuardedBridgeAction(context.Context, string, json.RawMessage, BridgeActionOptions) (json.RawMessage, error)
}

type displayActionBridge interface {
	DisplayAction(context.Context, string, int, json.RawMessage) (json.RawMessage, error)
}

// Execute 保留不带条件的旧入口，指定条件后要求服务完整支持校验。
func (o BridgeActionOptions) Execute(ctx context.Context, automation Automation, device string, action json.RawMessage) (json.RawMessage, error) {
	if o == (BridgeActionOptions{}) {
		return automation.ExecuteBridgeAction(ctx, device, action)
	}
	guarded, ok := automation.(guardedBridgeAutomation)
	if !ok {
		return nil, unavailable("guarded semantic action")
	}
	return guarded.ExecuteGuardedBridgeAction(ctx, device, action, o)
}

// SetText 复用普通文本写入的定位规则，指定条件后与其他语义动作走同一提交路径。
func (o BridgeActionOptions) SetText(ctx context.Context, automation Automation, request BridgeTextRequest) (json.RawMessage, error) {
	if o == (BridgeActionOptions{}) {
		return automation.BridgeSetText(ctx, request)
	}
	target, err := request.textTarget()
	if err != nil {
		return nil, err
	}
	action, err := target.SetTextAction(request.Text)
	if err != nil {
		return nil, err
	}
	defer clear(action)
	return o.Execute(ctx, automation, request.Device, action)
}

// ExecuteGuardedBridgeAction 只向指定显示提交一次，返回时优先报告执行期间发生的关屏。
func (s *Service) ExecuteGuardedBridgeAction(ctx context.Context, device string, action json.RawMessage, options BridgeActionOptions) (json.RawMessage, error) {
	if err := adb.ValidateSerial(device); err != nil {
		return nil, err
	}
	id := options.DisplayID
	if options.ExpectGeneration != "" {
		// 两种观察都对正整数先查归属，核对代号不通过时不会发出动作。
		if err := s.checkGeneration(ctx, ActionRequest{Device: device, DisplayID: id, ExpectGeneration: options.ExpectGeneration}); err != nil {
			return nil, err
		}
	}
	if id == nil {
		return s.ExecuteBridgeAction(ctx, device, action)
	}
	if err := s.confirmDisplay(ctx, device, id); err != nil {
		return nil, err
	}
	backend, ok := s.bridge.(displayActionBridge)
	if !ok {
		return nil, unavailable("display semantic action")
	}
	result, err := backend.DisplayAction(ctx, device, *id, action)
	if displayErr := s.confirmDisplay(ctx, device, id); displayErr != nil {
		return nil, displayErr
	}
	return result, err
}
