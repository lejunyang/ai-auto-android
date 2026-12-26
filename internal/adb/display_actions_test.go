package adb

// 测试用途：验证滚动、拖拽、连击、折线与判据指定显示时只作用于目标屏，尺寸读不到就拒绝，且省略显示时命令逐字不变。

import (
	"context"
	"reflect"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/process"
)

const windowDisplaysDump = `WINDOW MANAGER DISPLAY CONTENTS (dumpsys window displays)
  Display: mDisplayId=17 (organized)
    init=500x500 240dpi mMinSizeOfResizeableTaskDp=220 cur=500x500 app=500x500 rng=500x500-500x500
  Display: mDisplayId=7 (organized)
    init=720x1280 240dpi mMinSizeOfResizeableTaskDp=220 cur=1280x720 app=1280x720 rng=720x720-1280x1280
  Display: mDisplayId=0 (organized)
    init=320x640 160dpi mMinSizeOfResizeableTaskDp=220 cur=320x640 app=320x640 rng=320x320-640x640
`

// scriptedADB 按命令内容作答，避免测试依赖内部查询次序。
type scriptedADB struct {
	answers map[string]string
	inputs  []string
	calls   []string
}

func (f *scriptedADB) Run(_ context.Context, _ string, args []string, _ process.Options) (process.Result, error) {
	command := strings.Join(args, " ")
	f.calls = append(f.calls, command)
	if strings.Contains(command, " input ") {
		f.inputs = append(f.inputs, strings.SplitN(command, "shell ", 2)[1])
	}
	for key, value := range f.answers {
		if strings.Contains(command, key) {
			return process.Result{Stdout: []byte(value)}, nil
		}
	}
	if strings.HasPrefix(command, "devices") {
		return process.Result{Stdout: []byte(twoOnlineDevices)}, nil
	}
	return process.Result{}, nil
}

func TestScrollUsesTheRotatedSizeOfTheTargetDisplay(t *testing.T) {
	f := &scriptedADB{answers: map[string]string{"dumpsys window displays": windowDisplaysDump}}
	if _, err := NewClient("adb", f).WithDisplay(7).Scroll(context.Background(), "FIRST", ScrollUp, 0.5); err != nil {
		t.Fatal(err)
	}
	// 目标屏当前是 1280x720：中心 (640,360)，位移取高度的 25%。
	if want := []string{"input -d 7 swipe 640 540 640 180 300"}; !reflect.DeepEqual(f.inputs, want) {
		t.Fatalf("inputs=%v, want %v", f.inputs, want)
	}
}

func TestScrollNeverFallsBackToThePrimarySize(t *testing.T) {
	for name, dump := range map[string]string{"missing display": strings.ReplaceAll(windowDisplaysDump, "mDisplayId=7 ", "mDisplayId=8 "), "empty": ""} {
		t.Run(name, func(t *testing.T) {
			f := &scriptedADB{answers: map[string]string{"dumpsys window displays": dump, "wm size": "Physical size: 320x640"}}
			_, err := NewClient("adb", f).WithDisplay(7).Scroll(context.Background(), "FIRST", ScrollUp, 0.5)
			assertAppErrorCode(t, err, apperr.CodeActionFailed)
			if len(f.inputs) != 0 || strings.Contains(strings.Join(f.calls, "\n"), "wm size") {
				t.Fatal("scrolled or used the primary size", f.calls)
			}
		})
	}
}

func TestCompositeGesturesTargetTheDisplayOnEveryEvent(t *testing.T) {
	calls := map[string]func(*Client) error{
		"drag": func(c *Client) error {
			_, e := c.Drag(context.Background(), "FIRST", Point{1, 2}, Point{3, 4}, 500)
			return e
		},
		"multiTap": func(c *Client) error { _, e := c.MultiTap(context.Background(), "FIRST", Point{5, 6}, 2); return e },
		"path": func(c *Client) error {
			_, e := c.PathGesture(context.Background(), "FIRST", []Point{{1, 1}, {9, 9}}, pathDurMinMS)
			return e
		},
	}
	for name, call := range calls {
		t.Run(name, func(t *testing.T) {
			legacy, target := &scriptedADB{}, &scriptedADB{}
			if err := call(NewClient("adb", legacy)); err != nil {
				t.Fatal(err)
			}
			if err := call(NewClient("adb", target).WithDisplay(7)); err != nil {
				t.Fatal(err)
			}
			if len(legacy.inputs) == 0 || len(legacy.inputs) != len(target.inputs) {
				t.Fatal(legacy.inputs, target.inputs)
			}
			for index, command := range target.inputs {
				if !strings.HasPrefix(command, "input -d 7 ") || strings.Replace(command, "-d 7 ", "", 1) != legacy.inputs[index] {
					t.Fatal(command, legacy.inputs[index])
				}
			}
		})
	}
}

func TestDeeplinkOpensOnTheTargetDisplay(t *testing.T) {
	for _, target := range []bool{false, true} {
		f := &scriptedADB{}
		c := NewClient("adb", f)
		want := "shell am start -a android.intent.action.VIEW -d geo:1,2 -p com.example.app"
		if target {
			c = c.WithDisplay(7)
			want = "shell am start --display 7 -a android.intent.action.VIEW -d geo:1,2 -p com.example.app"
		}
		if _, err := c.OpenDeeplink(context.Background(), "FIRST", "geo:1,2", "com.example.app"); err != nil {
			t.Fatal(err)
		}
		if last := f.calls[len(f.calls)-1]; !strings.HasSuffix(last, want) {
			t.Fatal(last)
		}
	}
}

func windowsDump(displays ...string) string {
	return `<?xml version='1.0' encoding='UTF-8'?><displays>` + strings.Join(displays, "") + `</displays>`
}

func windowXML(kind, focused, packageName, text string) string {
	return `<window type="` + kind + `" focused="` + focused + `"><hierarchy rotation="0"><node package="` + packageName +
		`" class="a" text="` + text + `"/></hierarchy></window>`
}

func predicateOn(t *testing.T, id int, dump string, predicate Predicate) (PredicateResult, error) {
	t.Helper()
	f := &scriptedADB{answers: map[string]string{"exec-out cat": dump, "getprop": "35"}}
	predicate.TimeoutMS = 1
	return NewClient("adb", f).WithDisplay(id).AwaitPredicate(context.Background(), "FIRST", predicate)
}

func TestPredicatesOnlySeeTheTargetDisplay(t *testing.T) {
	dump := windowsDump(
		`<display id="0">`+windowXML("TYPE_APPLICATION", "true", "com.main", "Send")+`</display>`,
		`<display id="7">`+windowXML("TYPE_SYSTEM", "false", "com.android.systemui", "12:00")+
			windowXML("TYPE_APPLICATION", "true", "com.dialog", "OK")+
			windowXML("TYPE_APPLICATION", "false", "com.virtual", "Save")+`</display>`,
	)
	for _, tt := range []struct {
		name      string
		predicate Predicate
		satisfied bool
	}{
		{"same screen window below", Predicate{Kind: PredicateText, Operator: OperatorExists, Selector: NodeSelector{Text: "Save"}}, true},
		{"node on the primary display", Predicate{Kind: PredicateText, Operator: OperatorExists, Selector: NodeSelector{Text: "Send"}}, false},
		{"unfocused system window", Predicate{Kind: PredicateText, Operator: OperatorExists, Selector: NodeSelector{Text: "12:00"}}, false},
		{"foreground is the focused window", Predicate{Kind: PredicatePackage, Operator: OperatorEquals, Expected: "com.dialog"}, true},
	} {
		t.Run(tt.name, func(t *testing.T) {
			result, err := predicateOn(t, 7, dump, tt.predicate)
			if err != nil || result.Satisfied != tt.satisfied {
				t.Fatal(result, err)
			}
		})
	}
}

func TestForegroundWithoutFocusIsTheTopApplicationWindow(t *testing.T) {
	dump := windowsDump(`<display id="7">` + windowXML("TYPE_INPUT_METHOD", "false", "com.ime", "q") +
		windowXML("TYPE_APPLICATION", "false", "com.virtual", "Save") + `</display>`)
	result, err := predicateOn(t, 7, dump, Predicate{Kind: PredicatePackage, Operator: OperatorEquals, Expected: "com.virtual"})
	if err != nil || !result.Satisfied {
		t.Fatal(result, err)
	}
}

func TestAnEmptyDisplayIsAnEmptyScreenButNeverStable(t *testing.T) {
	dump := windowsDump(`<display id="0">` + windowXML("TYPE_APPLICATION", "true", "com.main", "Save") + `</display>`)
	save := NodeSelector{Text: "Save"}
	for _, tt := range []struct {
		predicate Predicate
		satisfied bool
	}{
		{Predicate{Kind: PredicateText, Operator: OperatorExists, Selector: save}, false},
		{Predicate{Kind: PredicateText, Operator: OperatorNotExists, Selector: save}, true},
		{Predicate{Kind: PredicateUIStable, Operator: OperatorStable, StableDurationMS: 1}, false},
	} {
		result, err := predicateOn(t, 7, dump, tt.predicate)
		if err != nil || result.Satisfied != tt.satisfied {
			t.Fatal(tt.predicate, result, err)
		}
	}
	// 读不到任何窗口是观察失败，不能当作空屏让 notExists 成立。
	_, err := predicateOn(t, 7, "", Predicate{Kind: PredicateText, Operator: OperatorNotExists, Selector: save})
	assertAppErrorCode(t, err, apperr.CodeWindowsUnavailable)
}

func TestScrollUntilRefusesAnEmptyDisplay(t *testing.T) {
	f := &scriptedADB{answers: map[string]string{"exec-out cat": windowsDump(`<display id="0">` + windowXML("TYPE_APPLICATION", "true", "com.main", "Save") + `</display>`), "getprop": "35"}}
	_, err := NewClient("adb", f).WithDisplay(7).ScrollUntil(context.Background(), "FIRST", ScrollUp, 0.5, 3,
		Predicate{Kind: PredicateText, Operator: OperatorExists, Selector: NodeSelector{Text: "Save"}})
	assertAppErrorCode(t, err, apperr.CodeDisplayEmpty)
	if len(f.inputs) != 0 {
		t.Fatal("scrolled an empty display", f.inputs)
	}
}
