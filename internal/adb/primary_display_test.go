package adb

// 测试用途：验证物理屏选择、旋转后的逻辑像素点以及无法解析时的干净 PNG 回退。

import (
	"context"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/process"
)

const samsungSurfaces = "Display 4630946474867211650 (HWC display 0): port=130\nDisplay 4630946213010294403 (HWC display 3): port=131\n"
const samsungViewports = "mViewports=[DisplayViewport{isActive=true, displayId=1, uniqueId='local:4630946474867211650', orientation=0}, DisplayViewport{valid=true, isActive=true, displayId=0, uniqueId='local:4630946213010294403', orientation=1, logicalFrame=Rect(0, 0 - 2316, 904)}]"

func TestScreenshotMultiDisplayAndFallback(t *testing.T) {
	for _, tc := range []struct {
		name, surfaces, viewports, physical string
	}{
		{"active primary", samsungSurfaces, samsungViewports, "4630946213010294403"},
		{"malformed viewport", samsungSurfaces, "dumpsys: unknown output", ""},
		{"malformed surfaces", "dumpsys: unsupported", "", ""},
		{"inactive primary", samsungSurfaces, "DisplayViewport{isActive=false, displayId=0, uniqueId='local:4630946213010294403'}", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			results := []process.Result{{Stdout: []byte(twoOnlineDevices)}, {Stdout: []byte(tc.surfaces)}}
			if tc.surfaces == samsungSurfaces {
				results = append(results, process.Result{Stdout: []byte(tc.viewports)})
			}
			results = append(results, process.Result{Stdout: validPNG(t)})
			f := &fakeADB{results: results, errors: make([]error, len(results))}
			if _, err := NewClient("adb", f).Screenshot(context.Background(), "FIRST"); err != nil {
				t.Fatal(err)
			}
			args := []string{"-s", "FIRST", "exec-out", "screencap", "-p"}
			if tc.physical != "" {
				args = append(args, "-d", tc.physical)
			}
			assertArgs(t, f.calls[len(results)-1], append(args[:3], strings.Join(args[3:], " ")+" 2>/dev/null")...)
		})
	}
}

func TestPrimaryDisplayReportsCurrentGeometry(t *testing.T) {
	for _, test := range []struct {
		dump    string
		w, h, r int
	}{
		{samsungViewports, 2316, 904, 1},
		{"mBaseDisplayInfo=DisplayInfo{displayId 0, real 123 x 456, rotation 0,}\n" +
			"mOverrideDisplayInfo=DisplayInfo{displayId 0, real 456 x 123, rotation 3,}", 456, 123, 3},
	} {
		f := &fakeADB{results: []process.Result{{Stdout: []byte(samsungSurfaces)}, {Stdout: []byte(test.dump)}}, errors: []error{nil, nil}}
		got, err := NewClient("adb", f).PrimaryDisplay(context.Background(), "FIRST")
		if err != nil || got.Width != test.w || got.Height != test.h || got.Rotation != test.r {
			t.Fatalf("PrimaryDisplay = %+v, %v", got, err)
		}
	}
}

func TestAssistPowerBoundToApprovedTransport(t *testing.T) {
	f := &fakeADB{results: []process.Result{
		{Stdout: []byte(twoOnlineDevices)},
		{Stdout: []byte("DEVICE-HARDWARE-SERIAL\r\n")},
		{Stdout: []byte(twoOnlineDevices)}, {},
		{Stdout: []byte("List of devices attached\nFIRST\tdevice transport_id:5\n")},
	}, errors: []error{nil, nil, nil, nil, nil}}
	c := NewClient("adb", f)
	device, err := c.AssistDevice(context.Background(), "FIRST")
	if err != nil {
		t.Fatal(err)
	}
	c = c.ForAssist(device)
	if serial := c.AssistHardwareSerial(context.Background(), "FIRST"); serial != "DEVICE-HARDWARE-SERIAL" {
		t.Fatalf("property = %q", serial)
	}
	assertArgs(t, f.calls[1], "-s", "FIRST", "-t", "1", "shell", "getprop", "ro.serialno")
	if _, err := c.Key(context.Background(), "FIRST", "POWER"); err != nil {
		t.Fatal(err)
	}
	assertArgs(t, f.calls[3], "-s", "FIRST", "-t", "1", "shell", "input", "keyevent", "KEYCODE_POWER")
	if _, err := c.Tap(context.Background(), "FIRST", 5, 7); err == nil || len(f.calls) != 5 {
		t.Fatalf("tap on changed transport, calls=%v err=%v", f.calls, err)
	}
}

func TestAssistRejectsDuplicateSerial(t *testing.T) {
	f := &fakeADB{results: []process.Result{{
		Stdout: []byte(twoOnlineDevices + "FIRST\toffline transport_id:3\n"),
	}}, errors: []error{nil}}
	_, err := NewClient("adb", f).AssistDevice(context.Background(), "FIRST")
	assertAppErrorCode(t, err, "MULTIPLE_DEVICES")
}
