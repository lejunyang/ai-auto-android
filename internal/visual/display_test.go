package visual

// 测试用途：验证视觉候选与动作指定虚拟屏时，取证、执行与复核都只作用于该屏，被遮挡或窗口不符时零提交。

import (
	"context"
	"errors"
	"reflect"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/protocol"
)

type displayInputFake struct {
	calls []string
	err   error
}

func (f *displayInputFake) record(name string, values ...int) (adb.ActionResult, error) {
	parts := []string{name}
	for _, value := range values {
		parts = append(parts, strconv.Itoa(value))
	}
	f.calls = append(f.calls, strings.Join(parts, " "))
	return adb.ActionResult{}, f.err
}
func (f *displayInputFake) Tap(_ context.Context, _ string, x, y int) (adb.ActionResult, error) {
	return f.record("tap", x, y)
}
func (f *displayInputFake) LongPress(_ context.Context, _ string, x, y, d int) (adb.ActionResult, error) {
	return f.record("long", x, y, d)
}
func (f *displayInputFake) Swipe(_ context.Context, _ string, x1, y1, x2, y2, d int) (adb.ActionResult, error) {
	return f.record("swipe", x1, y1, x2, y2, d)
}

// displayBackendFake 在收到输入后换成另一版界面，模拟动作生效。
type displayBackendFake struct {
	t             *testing.T
	input         *displayInputFake
	before, after string
}

func (f *displayBackendFake) DeviceInfo(context.Context, string) (protocol.Device, error) {
	return desktopDevice(), nil
}
func (f *displayBackendFake) Hierarchy(context.Context, string) (adb.Hierarchy, error) {
	source := f.before
	if len(f.input.calls) > 0 {
		source = f.after
	}
	return adb.Hierarchy{Format: "uiautomator-windows-xml", XML: source, Bytes: len(source), SHA256: hashDesktopBytes([]byte(source))}, nil
}
func (f *displayBackendFake) Screenshot(context.Context, string) (adb.Screenshot, error) {
	data := desktopPNG(f.t, 100, 200, false)
	return adb.Screenshot{Bytes: data, SHA256: hashDesktopBytes(data)}, nil
}

type displayResolverFake struct {
	target DisplayTarget
	err    error
	asked  []int
}

func (f *displayResolverFake) VisualDisplay(_ context.Context, _ string, id int) (DisplayTarget, error) {
	f.asked = append(f.asked, id)
	return f.target, f.err
}

func displayWindowsXML(windows ...string) string {
	return `<?xml version="1.0" encoding="UTF-8"?><displays><display id="7">` + strings.Join(windows, "") + `</display></displays>`
}

func displayWindowXML(kind, focused, bounds, packageName, label string) string {
	return `<window type="` + kind + `" focused="` + focused + `" bounds="` + bounds + `"><hierarchy rotation="0">` +
		`<node class="android.widget.FrameLayout" package="` + packageName + `" bounds="[0,0][100,200]">` +
		`<node class="android.widget.Button" package="` + packageName + `" text="` + label + `" bounds="[20,40][60,80]"/>` +
		`</node></hierarchy></window>`
}

func displayServices(t *testing.T, before, after string) (*DesktopAttestedActionService, *DesktopProposalService, *displayInputFake, *displayResolverFake) {
	t.Helper()
	input := &displayInputFake{}
	resolver := &displayResolverFake{target: DisplayTarget{Backend: &displayBackendFake{t: t, input: input, before: before, after: after}, Input: input, DensityDPI: 240}}
	now := func() time.Time { return desktopTime("2026-08-01T09:00:00Z") }
	id := func() string { return "019fbcaa-0000-7000-8000-000000000060" }
	// 主屏后端任何一次调用都是错误：它会因为没有准备数据而越界。
	primary := &attestedBackend{}
	return NewDesktopAttestedActionService(primary, nil, DesktopAttestedActionOptions{Now: now, ObservationID: id, Displays: resolver}),
		NewDesktopProposalService(primary, DesktopOptions{Now: now, ObservationID: id, Displays: resolver}), input, resolver
}

func displayRequest(action DesktopVisualAction) DesktopAttestedActionRequest {
	id := 7
	return DesktopAttestedActionRequest{Device: "SERIAL", DisplayID: &id, ExpectedPackage: "com.example.notes", Target: DesktopTarget{Label: "Save"}, Action: action}
}

func TestDisplayVisualActionsStayInsideTheCandidate(t *testing.T) {
	before := displayWindowsXML(displayWindowXML("TYPE_APPLICATION", "true", "[0,0][100,200]", "com.example.notes", "Save"))
	after := strings.Replace(before, `text="Save"`, `text="Saved"`, 1)
	for _, tt := range []struct {
		action DesktopVisualAction
		want   string
	}{
		{DesktopVisualAction{Type: VisualActionTap}, "tap 40 60"},
		{DesktopVisualAction{Type: VisualActionLongClick}, "long 40 60 600"},
		{DesktopVisualAction{Type: VisualActionLongClick, DurationMS: 900}, "long 40 60 900"},
		{DesktopVisualAction{Type: VisualActionSwipe, Direction: VisualSwipeUp}, "swipe 40 72 40 48 300"},
		{DesktopVisualAction{Type: VisualActionSwipe, Direction: VisualSwipeRight, DurationMS: 400}, "swipe 28 60 52 60 400"},
	} {
		t.Run(tt.want, func(t *testing.T) {
			service, _, input, resolver := displayServices(t, before, after)
			result := service.ProposeAndExecute(context.Background(), displayRequest(tt.action))
			if !result.Succeeded || result.Route != displayActionRoute || *result.ActionCommits != 1 {
				t.Fatalf("%+v", result)
			}
			if !reflect.DeepEqual(input.calls, []string{tt.want}) || !reflect.DeepEqual(resolver.asked, []int{7}) {
				t.Fatal(input.calls, resolver.asked)
			}
		})
	}
}

func TestDisplayVisualActionRejectsBeforeTouching(t *testing.T) {
	app := displayWindowXML("TYPE_APPLICATION", "true", "[0,0][100,200]", "com.example.notes", "Save")
	for name, tt := range map[string]struct {
		source string
		action DesktopVisualAction
		code   Code
	}{
		"covered by the input method": {displayWindowsXML(displayWindowXML("TYPE_INPUT_METHOD", "false", "[0,50][100,200]", "com.ime", "q"), app), DesktopVisualAction{Type: VisualActionTap}, CodeCandidateInvalid},
		"another app on top":          {displayWindowsXML(displayWindowXML("TYPE_APPLICATION", "true", "[0,0][100,200]", "com.other.app", "Save"), strings.Replace(app, `focused="true"`, `focused="false"`, 1)), DesktopVisualAction{Type: VisualActionTap}, CodeForegroundPackageChanged},
		"rotated display":             {strings.Replace(displayWindowsXML(app), `rotation="0"`, `rotation="1"`, 1), DesktopVisualAction{Type: VisualActionTap}, CodeScreenInvalid},
		"primary hierarchy":           {desktopHierarchy("0", "Save", "x").XML, DesktopVisualAction{Type: VisualActionTap}, CodeObservationInvalid},
		"too short to long click":     {displayWindowsXML(app), DesktopVisualAction{Type: VisualActionLongClick, DurationMS: 100}, CodeActionFailed},
	} {
		t.Run(name, func(t *testing.T) {
			service, _, input, _ := displayServices(t, tt.source, tt.source)
			result := service.ProposeAndExecute(context.Background(), displayRequest(tt.action))
			if result.Succeeded || result.CommitStatus != ActionCommitNotCommitted || result.ErrorCode != tt.code || len(input.calls) != 0 {
				t.Fatalf("%+v %v", result, input.calls)
			}
		})
	}
}

func TestDisplayVisualActionReportsUncertainOutcomes(t *testing.T) {
	source := displayWindowsXML(displayWindowXML("TYPE_APPLICATION", "true", "[0,0][100,200]", "com.example.notes", "Save"))
	service, _, _, _ := displayServices(t, source, source)
	if result := service.ProposeAndExecute(context.Background(), displayRequest(DesktopVisualAction{Type: VisualActionTap})); result.Succeeded || result.ErrorCode != CodePostActionVerification {
		t.Fatalf("an action without any visible change must not succeed: %+v", result)
	}
	service, _, input, _ := displayServices(t, source, source)
	input.err = errors.New("adb lost")
	if result := service.ProposeAndExecute(context.Background(), displayRequest(DesktopVisualAction{Type: VisualActionTap})); result.CommitStatus != ActionCommitUnknown || result.ActionCommits != nil {
		t.Fatalf("%+v", result)
	}
}

func TestDisplayVisualToolsNeverFallBackToPrimary(t *testing.T) {
	service, proposals, input, resolver := displayServices(t, "", "")
	resolver.err = apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil)
	result := service.ProposeAndExecute(context.Background(), displayRequest(DesktopVisualAction{Type: VisualActionTap}))
	if result.ErrorCode != Code(apperr.CodeDisplayNotFound) || result.CommitStatus != ActionCommitNotCommitted || len(input.calls) != 0 {
		t.Fatalf("%+v", result)
	}
	id := 7
	request := DesktopProposalRequest{Device: "SERIAL", DisplayID: &id, ExpectedPackage: "com.example.notes", Target: DesktopTarget{Label: "Save"}}
	var failure *apperr.Error
	if _, err := proposals.Propose(context.Background(), request); !errors.As(err, &failure) || failure.Code != apperr.CodeDisplayNotFound {
		t.Fatal(err)
	}
	// 没有显示后端的构建同样拒绝，不能忽略编号改看主屏。
	if _, err := NewDesktopProposalService(&attestedBackend{}, DesktopOptions{}).Propose(context.Background(), request); ErrorCode(err) != CodeActionNotAuthorized {
		t.Fatal(err)
	}
}

func TestDisplayProposalReadsTheTargetDisplay(t *testing.T) {
	source := displayWindowsXML(displayWindowXML("TYPE_APPLICATION", "true", "[0,0][100,200]", "com.example.notes", "Save"))
	_, proposals, _, _ := displayServices(t, source, source)
	id := 7
	lease, err := proposals.Propose(context.Background(), DesktopProposalRequest{Device: "SERIAL", DisplayID: &id, ExpectedPackage: "com.example.notes", Target: DesktopTarget{Label: "Save"}})
	if err != nil {
		t.Fatal(err)
	}
	defer lease.Close()
	assertPointClose(t, lease.Bundle().Candidates[0].Point, NormalizedPoint{X: 0.4, Y: 0.3})
}
