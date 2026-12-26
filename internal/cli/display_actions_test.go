package cli

// 测试用途：验证滚动、拖拽、连击、折线、深链与判据命令把 --display 交给共享服务，且非法编号不触达设备。

import (
	"context"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/service"
)

func TestDisplayGesturesReachSharedService(t *testing.T) {
	for _, args := range [][]string{
		{"action", "scroll", "--direction", "down"},
		{"action", "drag", "--x1", "1", "--y1", "2", "--x2", "3", "--y2", "4"},
		{"action", "multi-tap", "--x", "1", "--y", "2"},
		{"action", "path-gesture", "--points", "1,2 3,4"},
		{"action", "deeplink", "--uri", "geo:1,2"},
	} {
		t.Run(args[1], func(t *testing.T) {
			request := runActionCommand(t, append(args, "--device", "SERIAL", "--display", "7")...)
			if request.DisplayID == nil || *request.DisplayID != 7 {
				t.Fatalf("target missing: %+v", request)
			}
			if request = runActionCommand(t, append(args, "--device", "SERIAL")...); request.DisplayID != nil {
				t.Fatalf("legacy command gained a target: %+v", request)
			}
		})
	}
}

type checkCapture struct {
	service.Automation
	until []service.PredicateRequest
}

func (f *checkCapture) record(r service.PredicateRequest) (service.PredicateOutcome, error) {
	f.until = append(f.until, r)
	return service.PredicateOutcome{DisplayID: r.DisplayID, Satisfied: true}, nil
}
func (f *checkCapture) Wait(_ context.Context, r service.PredicateRequest) (service.PredicateOutcome, error) {
	return f.record(r)
}
func (f *checkCapture) Assert(_ context.Context, r service.PredicateRequest) (service.PredicateOutcome, error) {
	return f.record(r)
}
func (f *checkCapture) ScrollUntil(_ context.Context, r service.ScrollUntilRequest) (service.PredicateOutcome, error) {
	return f.record(r.Until)
}

func TestDisplayChecksReachSharedService(t *testing.T) {
	for _, args := range [][]string{
		{"check", "wait", "--kind", "text", "--operator", "exists", "--text", "Save"},
		{"check", "assert", "--kind", "text", "--operator", "exists", "--text", "Save"},
		{"check", "scroll-until", "--direction", "up", "--kind", "text", "--operator", "exists", "--text", "Save"},
	} {
		t.Run(args[1], func(t *testing.T) {
			f := &checkCapture{}
			run := func(extra ...string) int {
				app, _ := testApp(&commandExecutor{}, "")
				app.Automation = f
				return app.Run(context.Background(), append(append(append([]string{}, args...), "--device", "SERIAL", "--json"), extra...))
			}
			if run("--display", "7") != 0 || run() != 0 || len(f.until) != 2 {
				t.Fatal(f.until)
			}
			if f.until[0].DisplayID == nil || *f.until[0].DisplayID != 7 || f.until[1].DisplayID != nil {
				t.Fatal(f.until)
			}
			for _, bad := range []string{"-1", "x", "2147483648", ""} {
				if run("--display", bad) == 0 {
					t.Fatal("accepted", bad)
				}
			}
			if len(f.until) != 2 {
				t.Fatal("an invalid display reached the service")
			}
		})
	}
}
