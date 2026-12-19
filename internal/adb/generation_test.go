package adb

// 测试用途：验证界面代号对同一界面稳定、对落点与文字变化敏感，并忽略焦点抖动与系统界面。

import (
	"strings"
	"testing"
)

const generationBase = `<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation="0">` +
	`<node package="com.example" class="android.widget.FrameLayout" bounds="[0,0][100,200]" focused="false">` +
	`<node package="com.example" class="android.widget.Button" text="OK" resource-id="ok" bounds="[10,10][50,30]" focused="false"/>` +
	`</node>` +
	`<node package="com.android.systemui" class="android.widget.TextView" text="12:00" bounds="[0,0][100,10]"/>` +
	`</hierarchy>`

func TestHierarchyGenerationIsStableAndSensitive(t *testing.T) {
	base, err := HierarchyGeneration(generationBase)
	if err != nil || !ValidGeneration(base) {
		t.Fatalf("generation = %q, %v", base, err)
	}
	same := strings.ReplaceAll(generationBase, `focused="false"`, `focused="true"`)
	same = strings.Replace(same, `text="12:00"`, `text="12:01"`, 1)
	if got, _ := HierarchyGeneration(same); got != base {
		t.Fatalf("focus or system UI changed the generation: %s vs %s", got, base)
	}
	for name, changed := range map[string]string{
		"text":   strings.Replace(generationBase, `text="OK"`, `text="Cancel"`, 1),
		"bounds": strings.Replace(generationBase, `[10,10][50,30]`, `[10,40][50,60]`, 1),
		"node":   strings.Replace(generationBase, `</node><node package="com.android.systemui"`, `<node package="com.example" class="android.widget.Button" bounds="[0,0][1,1]"/></node><node package="com.android.systemui"`, 1),
	} {
		if got, _ := HierarchyGeneration(changed); got == base {
			t.Fatalf("%s change kept generation %s", name, got)
		}
	}
}

func TestHierarchyGenerationRejectsEmptyAndInvalid(t *testing.T) {
	for _, document := range []string{"", "<hierarchy", "not xml"} {
		if _, err := HierarchyGeneration(document); err == nil {
			t.Fatalf("accepted %q", document)
		}
	}
	if ValidGeneration("h1-XYZ") || ValidGeneration("abc") || !ValidGeneration("h1-0123456789abcdef") {
		t.Fatal("ValidGeneration")
	}
}
