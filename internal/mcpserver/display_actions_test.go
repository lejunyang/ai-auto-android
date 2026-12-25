package mcpserver

// 测试用途：验证滚动、判据与视觉工具的 displayId 到达服务层、错误码不丢，且省略时行为不变。

import (
	"context"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/service"
	"github.com/lejunyang/ai-auto-android/internal/visual"
	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type predicateDisplayFake struct {
	displayAutomationFake
	requests []service.PredicateRequest
}

func (f *predicateDisplayFake) answer(request service.PredicateRequest) (service.PredicateOutcome, error) {
	f.requests = append(f.requests, request)
	if f.failure != nil {
		return service.PredicateOutcome{}, f.failure
	}
	return service.PredicateOutcome{DisplayID: request.DisplayID, Device: request.Device, Kind: request.Kind, Operator: request.Operator, Satisfied: true}, nil
}
func (f *predicateDisplayFake) Wait(_ context.Context, r service.PredicateRequest) (service.PredicateOutcome, error) {
	return f.answer(r)
}
func (f *predicateDisplayFake) Assert(_ context.Context, r service.PredicateRequest) (service.PredicateOutcome, error) {
	return f.answer(r)
}
func (f *predicateDisplayFake) ScrollUntil(_ context.Context, r service.ScrollUntilRequest) (service.PredicateOutcome, error) {
	return f.answer(r.Until)
}

func predicateArguments(tool string) map[string]any {
	arguments := map[string]any{"device": "SERIAL", "kind": "package", "operator": "equals", "expected": "dev.aiauto.fixture"}
	if tool == ToolScrollUntil {
		arguments["direction"] = "up"
	}
	return arguments
}

func TestMCPPredicatesForwardTheDisplayAndKeepErrorCodes(t *testing.T) {
	for _, tool := range []string{ToolWait, ToolAssert, ToolScrollUntil} {
		t.Run(tool, func(t *testing.T) {
			f := &predicateDisplayFake{}
			s := connectClient(t, f)
			for _, id := range []int{0, 7} {
				arguments := predicateArguments(tool)
				arguments["displayId"] = id
				r := callDisplayTool(t, s, tool, arguments, true)
				last := f.requests[len(f.requests)-1]
				if last.DisplayID == nil || *last.DisplayID != id || structuredObject(t, r)["displayId"] != float64(id) {
					t.Fatal("display target lost", last, structuredObject(t, r))
				}
			}
			r := callDisplayTool(t, s, tool, predicateArguments(tool), true)
			if _, present := structuredObject(t, r)["displayId"]; present || f.requests[2].DisplayID != nil {
				t.Fatal("legacy call gained a display")
			}
			for _, id := range []any{-1, 1.5, "7", 2147483648.0, nil} {
				arguments := predicateArguments(tool)
				arguments["displayId"] = id
				callDisplayTool(t, s, tool, arguments, false)
			}
			if len(f.requests) != 3 {
				t.Fatal("invalid display reached the service")
			}
			f.failure = apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil)
			arguments := predicateArguments(tool)
			arguments["displayId"] = 7
			if text := toolErrorText(t, callDisplayTool(t, s, tool, arguments, false)); !strings.Contains(text, apperr.CodeDisplayNotFound) {
				t.Fatal("lost error code", text)
			}
		})
	}
}

func TestMCPScrollForwardsTheDisplay(t *testing.T) {
	f := &displayAutomationFake{}
	s := connectClient(t, f)
	callDisplayTool(t, s, ToolActionExecute, map[string]any{"device": "SERIAL", "action": "ui.scroll", "displayId": 7, "direction": "down", "amount": 0.5}, true)
	if f.executed.DisplayID == nil || *f.executed.DisplayID != 7 || f.executed.Direction != "down" {
		t.Fatal("scroll target lost", f.executed)
	}
}

type displayVisualExecutor struct {
	requests []visual.DesktopAttestedActionRequest
}

func (f *displayVisualExecutor) ProposeAndExecute(_ context.Context, r visual.DesktopAttestedActionRequest) visual.DesktopAttestedActionResult {
	f.requests = append(f.requests, r)
	zero := 0
	return visual.DesktopAttestedActionResult{CommitStatus: visual.ActionCommitNotCommitted, ActionCommits: &zero, ErrorCode: visual.Code(apperr.CodeDisplayNotFound)}
}

type visualDisplayError struct{ asked []int }

func (f *visualDisplayError) VisualDisplay(_ context.Context, _ string, id int) (visual.DisplayTarget, error) {
	f.asked = append(f.asked, id)
	return visual.DisplayTarget{}, apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil)
}

func TestMCPVisualActionForwardsOnlyOwnedDisplays(t *testing.T) {
	executor := &displayVisualExecutor{}
	s := connectAttestedClient(t, executor)
	arguments := func(id any) map[string]any {
		return map[string]any{"device": "SERIAL", "displayId": id, "expectedPackage": "dev.aiauto.fixture", "target": map[string]any{"label": "x"}, "action": map[string]any{"type": "tap"}}
	}
	r := callDisplayTool(t, s, ToolVisualActionExecute, arguments(7), true)
	if len(executor.requests) != 1 || executor.requests[0].DisplayID == nil || *executor.requests[0].DisplayID != 7 ||
		structuredObject(t, r)["errorCode"] != apperr.CodeDisplayNotFound {
		t.Fatal(executor.requests, structuredObject(t, r))
	}
	// 主屏视觉动作必须省略编号并经 App 执行，显式 0 不能成为旁路。
	for _, id := range []any{0, -1, 1.5, "7", nil} {
		if r, err := s.CallTool(context.Background(), &mcp.CallToolParams{Name: ToolVisualActionExecute, Arguments: arguments(id)}); err == nil && !r.IsError && structuredObject(t, r)["errorCode"] != string(visual.CodeJSONInvalid) {
			t.Fatal("accepted", id, structuredObject(t, r))
		}
	}
	if len(executor.requests) != 1 {
		t.Fatal("invalid display reached the executor")
	}
}

func TestMCPVisualProposalKeepsTheDisplayErrorCode(t *testing.T) {
	resolver := &visualDisplayError{}
	runtime := newDesktopVisualRuntime(visual.NewDesktopProposalService(&desktopVisualBackend{}, visual.DesktopOptions{Displays: resolver}))
	s := connectVisualClient(t, &fakeAutomation{}, runtime)
	arguments := map[string]any{"device": "SERIAL", "displayId": 7, "expectedPackage": "dev.aiauto.fixture", "target": map[string]any{"label": "x"}}
	if text := toolErrorText(t, callDisplayTool(t, s, ToolVisualTargetPropose, arguments, false)); !strings.Contains(text, apperr.CodeDisplayNotFound) {
		t.Fatal(text)
	}
	arguments["displayId"] = 0
	callDisplayTool(t, s, ToolVisualTargetPropose, arguments, false)
	if len(resolver.asked) != 1 || resolver.asked[0] != 7 {
		t.Fatal(resolver.asked)
	}
}
