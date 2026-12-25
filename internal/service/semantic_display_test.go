package service

// 测试用途：验证虚拟屏语义快照的路由（先核对归属、不回退主屏）、参数校验、s1- 代号的稳定性，
// 以及动作带 s1- 代号时重读语义快照、界面变化即拒绝且不执行。

import (
	"context"
	"encoding/json"
	"errors"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type displaySnapshotBridge struct {
	fakeBridge
	raw      string
	err      error
	calls    int
	display  int
	maxDepth int
}

func (b *displaySnapshotBridge) DisplaySnapshot(_ context.Context, _ string, displayID, maxDepth int) (json.RawMessage, error) {
	b.calls++
	b.display, b.maxDepth = displayID, maxDepth
	return json.RawMessage(b.raw), b.err
}

const semanticScreen = `{"displayId":7,"maxDepth":64,"windows":[{"windowId":3,"kind":"application","layer":2,"active":true,"focused":true,
"bounds":{"left":0,"top":0,"right":720,"bottom":1280},
"root":{"packageName":"com.example","className":"android.widget.FrameLayout","bounds":{"left":0,"top":0,"right":720,"bottom":1280},"actions":[],"state":{},
"children":[{"packageName":"com.example","className":"android.widget.Button","text":"OK","bounds":{"left":0,"top":0,"right":10,"bottom":10},"actions":["click"],"state":{"enabled":true},"children":[]}]}}]}`

func semanticService(raw string) (*Service, *displaySnapshotBridge, *fakeDisplays, *fakeDirect, *fakeDirect) {
	main := &fakeDirect{}
	target := &fakeDirect{}
	helper := &fakeDisplays{}
	bridge := &displaySnapshotBridge{raw: raw}
	s := New(main, bridge)
	s.displays = helper
	s.displayTarget = func(int) DirectBackend { return target }
	return s, bridge, helper, main, target
}

func TestDisplaySemanticObservationChecksOwnershipAndReturnsWindows(t *testing.T) {
	s, bridge, helper, main, _ := semanticService(semanticScreen)
	id := 7
	result, err := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id})
	if err != nil {
		t.Fatal(err)
	}
	if helper.requires != 1 || bridge.calls != 1 || bridge.display != 7 || bridge.maxDepth != defaultSnapshotDepth || main.callCount != 0 {
		t.Fatalf("route: requires=%d calls=%d display=%d depth=%d main=%d", helper.requires, bridge.calls, bridge.display, bridge.maxDepth, main.callCount)
	}
	if result.Format != "accessibility-windows" || result.DisplaySnapshot == nil || len(result.DisplaySnapshot.Windows) != 1 ||
		result.DisplaySnapshot.Windows[0].Root.Children[0].Text != "OK" || !adb.ValidGeneration(result.Generation) || result.Snapshot != nil {
		t.Fatalf("result = %+v", result)
	}
}

func TestDisplaySemanticObservationRefusesBeforeCallingBridge(t *testing.T) {
	id := 7
	for _, request := range []ObserveRequest{
		{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id, TargetPackage: "com.example"},
		{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id, MaxDepth: 101},
	} {
		s, bridge, _, _, _ := semanticService(semanticScreen)
		if _, err := s.Observe(context.Background(), request); apperr.Protocol(err).Code != apperr.CodeInvalidArgument || bridge.calls != 0 {
			t.Fatalf("request=%+v err=%v calls=%d", request, err, bridge.calls)
		}
	}
	s, bridge, helper, _, _ := semanticService(semanticScreen)
	helper.err = apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil)
	if _, err := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id}); apperr.Protocol(err).Code != apperr.CodeDisplayNotFound || bridge.calls != 0 {
		t.Fatalf("err=%v calls=%d", err, bridge.calls)
	}
}

func TestDisplaySemanticObservationNeedsADisplayCapableBridge(t *testing.T) {
	s := New(&fakeDirect{}, &fakeBridge{})
	s.displays = &fakeDisplays{}
	id := 7
	if _, err := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id}); apperr.Protocol(err).Code != apperr.CodeCapabilityMissing {
		t.Fatalf("err=%v", err)
	}
	other, _, _, _, _ := semanticService(`{"displayId":8,"windows":[],"maxDepth":64}`)
	if _, err := other.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id}); apperr.Protocol(err).Code != apperr.CodeProtocol {
		t.Fatalf("mismatched display err=%v", err)
	}
	failing, bridge, _, _, _ := semanticService("")
	bridge.err = errors.New("boom")
	if _, err := failing.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id}); err == nil {
		t.Fatal("bridge error swallowed")
	}
}

func TestSemanticGenerationIsStableAndIgnoresFocusAndSystemUI(t *testing.T) {
	var base DisplaySemanticSnapshot
	if err := json.Unmarshal([]byte(semanticScreen), &base); err != nil {
		t.Fatal(err)
	}
	clone := func() []SemanticWindow {
		var copy DisplaySemanticSnapshot
		_ = json.Unmarshal([]byte(semanticScreen), &copy)
		return copy.Windows
	}
	want := SemanticGeneration(base.Windows)
	if want != SemanticGeneration(clone()) || !isSemanticGeneration(want) {
		t.Fatalf("unstable %s", want)
	}
	focused := clone()
	focused[0].Root.Children[0].State.Focused = true
	focused[0].Focused = false
	withSystem := append(clone(), SemanticWindow{Kind: "system", Root: SemanticNode{PackageName: systemUIPackage, Text: "12:01"}})
	for name, windows := range map[string][]SemanticWindow{"focus": focused, "systemui": withSystem} {
		if SemanticGeneration(windows) != want {
			t.Fatalf("%s changed the generation", name)
		}
	}
	text := clone()
	text[0].Root.Children[0].Text = "Delete"
	moved := clone()
	moved[0].Root.Children[0].Bounds.Left = 1
	checked := clone()
	checked[0].Root.Children[0].State.Checked = true
	for name, windows := range map[string][]SemanticWindow{"text": text, "bounds": moved, "checked": checked} {
		if SemanticGeneration(windows) == want {
			t.Fatalf("%s did not change the generation", name)
		}
	}
}

func TestActionBoundToSemanticGenerationRereadsSemantic(t *testing.T) {
	s, bridge, _, _, target := semanticService(semanticScreen)
	id := 7
	observed, err := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveSemantic, DisplayID: &id})
	if err != nil {
		t.Fatal(err)
	}
	request := ActionRequest{Device: "SERIAL", Action: ActionTap, X: 5, Y: 5, DisplayID: &id, ExpectGeneration: observed.Generation}
	if _, err := s.ExecuteAction(context.Background(), request); err != nil {
		t.Fatal(err)
	}
	if bridge.calls != 2 || target.tapX != 5 {
		t.Fatalf("calls=%d tap=%d", bridge.calls, target.tapX)
	}
	bridge.raw = `{"displayId":7,"maxDepth":64,"windows":[]}`
	target.callCount = 0
	if _, err := s.ExecuteAction(context.Background(), request); apperr.Protocol(err).Code != apperr.CodeObservationStale || target.callCount != 0 {
		t.Fatalf("err=%v calls=%d", err, target.callCount)
	}
	primary := request
	primary.DisplayID = nil
	if _, err := s.ExecuteAction(context.Background(), primary); apperr.Protocol(err).Code != apperr.CodeInvalidArgument {
		t.Fatalf("primary err=%v", err)
	}
}
