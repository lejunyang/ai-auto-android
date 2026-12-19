package assist

// 功能用途：提供会话的画面与坐标来源，主屏沿用 ADB 截屏，helper 虚拟屏经 displayd 取帧并拒绝回退主屏。

import (
	"context"
	"io"
	"strconv"
	"time"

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
	// startVideo 开始一段 H.264；segmentLimit 是一段最长持续多久后主动换段。
	startVideo(ctx context.Context, screen adb.PrimaryDisplay, w, h int, bitRate string) (videoStream, error)
	segmentLimit() time.Duration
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

// screenrecord 单段最长 180 秒，留 3 秒余量后主动换段。
func (primarySource) segmentLimit() time.Duration { return 183 * time.Second }

func (s primarySource) startVideo(ctx context.Context, screen adb.PrimaryDisplay, w, h int, bitRate string) (videoStream, error) {
	recording, err := s.client.StartScreenRecording(ctx, s.serial, screen, w, h, bitRate)
	if err != nil {
		return nil, err
	}
	return recording, nil
}

// helperDisplays 限定虚拟屏来源只需列屏和取帧两个 helper 方法。
type helperDisplays interface {
	List(context.Context, string) (vdisplay.ListResult, error)
	Capture(context.Context, string, int) (adb.Screenshot, error)
	OpenStream(context.Context, string, int, int) (*vdisplay.Stream, error)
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

// helper 推流没有时长上限，只在出错或需要恢复时换段。
func (virtualSource) segmentLimit() time.Duration { return 24 * time.Hour }

// startVideo 忽略缩放尺寸：helper 按虚拟屏自身尺寸编码，实际尺寸由流头给出。
func (s virtualSource) startVideo(ctx context.Context, _ adb.PrimaryDisplay, _, _ int, bitRate string) (videoStream, error) {
	rate, err := bitsPerSecond(bitRate)
	if err != nil {
		return nil, err
	}
	stream, err := s.displays.OpenStream(ctx, s.serial, s.id, rate)
	if err != nil {
		return nil, err
	}
	return helperStream{stream}, nil
}

// videoStream 是一段 Annex B 数据源；Close 可在读取结束前调用，失败时可重试。
type videoStream interface {
	io.Reader
	Close() error
}

// helperStream 额外提供实际编码尺寸和不重启编码器的关键帧请求。
type helperStream struct{ *vdisplay.Stream }

func (s helperStream) size() (int, int)  { return s.Width, s.Height }
func (s helperStream) requestKey() error { return s.RequestKey() }

// bitsPerSecond 把 --bit-rate 的 4M/800k 写法换成整数码率，并限制在 helper 接受的范围内。
func bitsPerSecond(value string) (int, error) {
	scale := 1
	switch value[len(value)-1] {
	case 'k', 'K':
		scale, value = 1000, value[:len(value)-1]
	case 'm', 'M':
		scale, value = 1000000, value[:len(value)-1]
	}
	n, err := strconv.Atoi(value)
	if err != nil || n <= 0 || n > 20000000/scale || n*scale < 500000 {
		return 0, apperr.New(apperr.CodeInvalidArgument, "Virtual display streams accept --bit-rate 500k..20M.", false, nil)
	}
	return n * scale, nil
}
