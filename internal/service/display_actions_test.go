package service

// 测试用途：验证滚动、手势、判据与视觉取证指定显示时的归属核对、无主屏回退，以及等待期间屏被关闭不误报成立。

import (
	"context"
	"strconv"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

type predicateDirect struct {
	fakeDirect
	awaits, scrolls int
	after           func()
}

func (f *predicateDirect) AwaitPredicate(context.Context, string, adb.Predicate) (adb.PredicateResult, error) {
	f.awaits++
	if f.after != nil {
		f.after()
	}
	return adb.PredicateResult{Device: "SERIAL", Kind: "node", Satisfied: true}, nil
}

func (f *predicateDirect) ScrollUntil(context.Context, string, adb.ScrollDirection, float64, int, adb.Predicate) (adb.PredicateResult, error) {
	f.scrolls++
	return adb.PredicateResult{Device: "SERIAL", Kind: "node", Satisfied: true}, nil
}

type listedDisplays struct {
	fakeDisplays
	screens []vdisplay.Screen
}

func (f *listedDisplays) List(context.Context, string) (vdisplay.ListResult, error) {
	return vdisplay.ListResult{Displays: f.screens}, f.err
}

func displayService(target DirectBackend, helper DisplayBackend) (*Service, *predicateDirect) {
	main := &predicateDirect{}
	s := New(main, nil)
	s.displays = helper
	s.displayTarget = func(int) DirectBackend { return target }
	return s, main
}

func TestPredicatesRunOnTheOwnedDisplayOnly(t *testing.T) {
	target, helper := &predicateDirect{}, &fakeDisplays{}
	s, main := displayService(target, helper)
	id := 7
	request := PredicateRequest{Device: "SERIAL", DisplayID: &id, Kind: "node", Operator: "notExists", Text: "x"}
	outcome, err := s.Wait(context.Background(), request)
	if err != nil || outcome.DisplayID == nil || *outcome.DisplayID != 7 || target.awaits != 1 {
		t.Fatal(outcome, err, target.awaits)
	}
	outcome, err = s.ScrollUntil(context.Background(), ScrollUntilRequest{Until: request, Direction: "up"})
	if err != nil || outcome.DisplayID == nil || target.scrolls != 1 {
		t.Fatal(outcome, err, target.scrolls)
	}
	// 每次都在开始前与返回前各核对一次归属。
	if helper.requires != 4 || main.awaits != 0 || main.scrolls != 0 {
		t.Fatal(helper.requires, main.awaits, main.scrolls)
	}
	helper.err = apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil)
	_, err = s.Wait(context.Background(), request)
	assertServiceCode(t, err, apperr.CodeDisplayNotFound)
	if target.awaits != 1 || main.awaits != 0 {
		t.Fatal("evaluated a display that is not owned")
	}
}

func TestAPredicateIsNotReportedAfterTheDisplayCloses(t *testing.T) {
	helper := &fakeDisplays{}
	target := &predicateDirect{after: func() { helper.err = apperr.New(apperr.CodeDisplayNotFound, "gone", false, nil) }}
	s, _ := displayService(target, helper)
	id := 7
	outcome, err := s.Wait(context.Background(), PredicateRequest{Device: "SERIAL", DisplayID: &id, Kind: "node", Operator: "notExists", Text: "x"})
	assertServiceCode(t, err, apperr.CodeDisplayNotFound)
	if outcome.Satisfied {
		t.Fatal("a closed display satisfied notExists")
	}
}

func TestExplicitPrimaryDoesNotNeedTheHelper(t *testing.T) {
	target := &predicateDirect{}
	s, main := displayService(target, nil)
	s.displays = nil
	id := 0
	if _, err := s.Wait(context.Background(), PredicateRequest{Device: "SERIAL", DisplayID: &id, Kind: "node", Operator: "exists", Text: "x"}); err != nil {
		t.Fatal(err)
	}
	if target.awaits != 1 || main.awaits != 0 {
		t.Fatal("explicit primary used the active window path")
	}
}

func TestVisualDisplayRequiresOwnershipAndRejectsPrimary(t *testing.T) {
	target := &fakeDirect{}
	helper := &listedDisplays{screens: []vdisplay.Screen{{DisplayID: 7, Width: 720, Height: 1280, DPI: 240}}}
	s, _ := displayService(target, helper)
	resolved, err := s.VisualDisplay(context.Background(), "SERIAL", 7)
	if err != nil || resolved.DensityDPI != 240 || resolved.Input == nil {
		t.Fatal(resolved, err)
	}
	if _, err := resolved.Backend.Screenshot(context.Background(), "SERIAL"); err != nil || helper.captures != 1 {
		t.Fatal("virtual frame must come from the helper", err)
	}
	for _, id := range []int{0, -1, 9} {
		_, err := s.VisualDisplay(context.Background(), "SERIAL", id)
		assertServiceCode(t, err, apperr.CodeDisplayNotFound)
	}
	helper.err = apperr.New(apperr.CodeDisplaydNotRunning, "stopped", false, nil)
	_, err = s.VisualDisplay(context.Background(), "SERIAL", 7)
	assertServiceCode(t, err, apperr.CodeDisplaydNotRunning)
}

type renumberedWindows struct {
	fakeDirect
	reads int
	label string
}

func (f *renumberedWindows) Hierarchy(context.Context, string) (adb.Hierarchy, error) {
	f.reads++
	return adb.Hierarchy{Format: "uiautomator-windows-xml", XML: `<displays><display id="7"><window title="a id=&quot;5&quot;" id="` +
		strconv.Itoa(f.reads) + `" layer="0"><hierarchy><node text="` + f.label + `" resource-id="x"/></hierarchy></window></display></displays>`}, nil
}

func TestVisualEvidenceIgnoresRenumberedWindowsButNotContent(t *testing.T) {
	target := &renumberedWindows{label: "Save"}
	s, _ := displayService(target, &listedDisplays{screens: []vdisplay.Screen{{DisplayID: 7, DPI: 240}}})
	resolved, err := s.VisualDisplay(context.Background(), "SERIAL", 7)
	if err != nil {
		t.Fatal(err)
	}
	read := func() adb.Hierarchy {
		h, err := resolved.Backend.Hierarchy(context.Background(), "SERIAL")
		if err != nil {
			t.Fatal(err)
		}
		return h
	}
	first, second := read(), read()
	if first.SHA256 != second.SHA256 || first.XML != second.XML || !strings.Contains(first.XML, `resource-id="x"`) || !strings.Contains(first.XML, `<display id="7">`) {
		t.Fatal(first.XML, second.XML)
	}
	target.label = "Saved"
	if read().SHA256 == first.SHA256 {
		t.Fatal("a content change must change the evidence")
	}
}
