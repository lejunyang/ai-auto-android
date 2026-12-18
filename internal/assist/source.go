package assist

// 功能用途：提供会话的画面与坐标来源，主屏沿用 ADB 截屏，helper 虚拟屏经 displayd 取帧并拒绝回退主屏。

import (
	"context"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

// screenSource 统一探测像素空间和抓取 PNG，监控循环与 JPEG 管线只依赖这一层。
type screenSource interface {
	probe(context.Context) (adb.PrimaryDisplay, error)
	capturePNG(context.Context, adb.PrimaryDisplay) (adb.Screenshot, error)
	// name 用于日志和面向人的提示，区分主屏与虚拟屏。
	name() string
}

type primarySource struct {
	client *adb.Client
	serial string
}

func (s primarySource) probe(ctx context.Context) (adb.PrimaryDisplay, error) {
	return s.client.PrimaryDisplay(ctx, s.serial)
}

func (s primarySource) capturePNG(ctx context.Context, screen adb.PrimaryDisplay) (adb.Screenshot, error) {
	return s.client.CapturePrimaryPNG(ctx, s.serial, screen)
}

func (primarySource) name() string { return "primary screen" }

// helperDisplays 限定虚拟屏来源只需列屏和取帧两个 helper 方法。
type helperDisplays interface {
	List(context.Context, string) (vdisplay.ListResult, error)
	Capture(context.Context, string, int) (adb.Screenshot, error)
}

type virtualSource struct {
	displays helperDisplays
	serial   string
	id       int
}

// probe 每次都经 display.list 确认目标仍归 helper 所有，屏被关闭时返回 DISPLAY_NOT_FOUND。
func (s virtualSource) probe(ctx context.Context) (adb.PrimaryDisplay, error) {
	list, err := s.displays.List(ctx, s.serial)
	if err != nil {
		return adb.PrimaryDisplay{}, err
	}
	for _, screen := range list.Displays {
		if screen.DisplayID == s.id {
			return adb.PrimaryDisplay{Width: screen.Width, Height: screen.Height}, nil
		}
	}
	return adb.PrimaryDisplay{}, apperr.New(apperr.CodeDisplayNotFound, "Display is not owned by this helper.", false, map[string]any{"displayId": s.id})
}

func (s virtualSource) capturePNG(ctx context.Context, _ adb.PrimaryDisplay) (adb.Screenshot, error) {
	return s.displays.Capture(ctx, s.serial, s.id)
}

func (virtualSource) name() string { return "virtual display" }
