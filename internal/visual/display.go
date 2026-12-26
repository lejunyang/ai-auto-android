package visual

// 功能用途：让视觉候选与原子视觉动作作用于 helper 拥有的虚拟屏，取证、复核与执行都绑定同一块屏。
//
// 主屏的动作经 App Bridge 在设备端复核并执行；虚拟屏没有这条通道，改由电脑侧在执行前重新取证比对，
// 再用带显示编号的 ADB 输入执行。模型本来就能对虚拟屏发坐标点按，这里不增加新的动作类型。

import (
	"context"
	"encoding/xml"
	"errors"
	"math"
	"strconv"
	"strings"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

const (
	displayActionRoute       = "adb-display-input"
	displayLongPressMS       = 600
	displaySwipeMS           = 300
	displaySystemUIPackage   = "com.android.systemui"
	displayApplicationWindow = "TYPE_APPLICATION"
)

// DisplayInput 是带显示编号的定向输入，只含视觉动作需要的三种手势。
type DisplayInput interface {
	Tap(context.Context, string, int, int) (adb.ActionResult, error)
	LongPress(context.Context, string, int, int, int) (adb.ActionResult, error)
	Swipe(context.Context, string, int, int, int, int, int) (adb.ActionResult, error)
}

// DisplayTarget 是一块已核对归属的虚拟屏，截图、层级与输入都只作用于它。
type DisplayTarget struct {
	Backend    DesktopBackend
	Input      DisplayInput
	DensityDPI int
}

// DisplayResolver 核对显示归属并返回取证与输入目标；失败时调用方不得改用主屏。
type DisplayResolver interface {
	VisualDisplay(ctx context.Context, device string, displayID int) (DisplayTarget, error)
}

func resolveDisplay(ctx context.Context, resolver DisplayResolver, device string, id int) (DisplayTarget, error) {
	if resolver == nil {
		return DisplayTarget{}, NewError(CodeActionNotAuthorized)
	}
	target, err := resolver.VisualDisplay(ctx, device, id)
	if err != nil {
		return DisplayTarget{}, err
	}
	if target.Backend == nil || target.Input == nil || target.DensityDPI <= 0 {
		return DisplayTarget{}, NewError(CodeScreenInvalid)
	}
	return target, nil
}

// displayErrorCode 保留虚拟屏链路自己的稳定错误码（如 DISPLAY_NOT_FOUND），不统一压成 OBSERVATION_INVALID。
func displayErrorCode(err error, fallback Code) Code {
	var failure *apperr.Error
	if ErrorCode(err) == "" && errors.As(err, &failure) {
		return Code(failure.Code)
	}
	return errorCodeOr(err, fallback)
}

type desktopXMLWindow struct {
	Type      string `xml:"type,attr"`
	Focused   bool   `xml:"focused,attr"`
	Bounds    string `xml:"bounds,attr"`
	Hierarchy struct {
		Rotation string           `xml:"rotation,attr"`
		Nodes    []desktopXMLNode `xml:"node"`
	} `xml:"hierarchy"`
}

// parseDisplayWindows 从单屏窗口列表中选出接收输入的应用窗口，并记下盖在它上面的窗口。
//
// 列表按从上到下排列。优先取有焦点的窗口；没有焦点信息时取最上层应用窗口。
// 不按期望包名去下层找：被盖住的窗口点不到，返回它会点中别的内容。
func parseDisplayWindows(source string) (desktopHierarchyDocument, error) {
	var root struct {
		XMLName  xml.Name `xml:"displays"`
		Displays []struct {
			Windows []desktopXMLWindow `xml:"window"`
		} `xml:"display"`
	}
	if err := xml.NewDecoder(strings.NewReader(source)).Decode(&root); err != nil || len(root.Displays) != 1 {
		return desktopHierarchyDocument{}, NewError(CodeObservationInvalid)
	}
	windows := root.Displays[0].Windows
	owner := func(window desktopXMLWindow) string {
		if len(window.Hierarchy.Nodes) != 1 {
			return ""
		}
		return window.Hierarchy.Nodes[0].Package
	}
	selected := -1
	for index, window := range windows {
		if window.Focused {
			selected = index
			break
		}
		if selected < 0 && window.Type == displayApplicationWindow && owner(window) != displaySystemUIPackage {
			selected = index
		}
	}
	if selected < 0 || adb.ValidatePackageName(owner(windows[selected])) != nil {
		return desktopHierarchyDocument{}, NewError(CodeObservationInvalid)
	}
	rotation, err := strconv.Atoi(windows[selected].Hierarchy.Rotation)
	if err != nil || rotation != 0 {
		// helper 截图不随显示旋转，坐标与画面对不上时宁可拒绝。
		return desktopHierarchyDocument{}, NewError(CodeScreenInvalid)
	}
	document := desktopHierarchyDocument{
		foregroundPackage: owner(windows[selected]),
		root:              windows[selected].Hierarchy.Nodes[0],
	}
	for _, window := range windows[:selected] {
		bounds, ok := parsePixelBounds(window.Bounds)
		if !ok {
			return desktopHierarchyDocument{}, NewError(CodeObservationInvalid)
		}
		document.occluders = append(document.occluders, bounds)
	}
	return document, nil
}

func parsePixelBounds(source string) (PixelBounds, bool) {
	match := desktopBoundsPattern.FindStringSubmatch(source)
	if len(match) != 5 {
		return PixelBounds{}, false
	}
	var values [4]int
	for index := range values {
		value, err := strconv.Atoi(match[index+1])
		if err != nil {
			return PixelBounds{}, false
		}
		values[index] = value
	}
	return PixelBounds{Left: values[0], Top: values[1], Right: values[2], Bottom: values[3]}, true
}

// visibleCandidates 去掉落点被上层窗口（输入法、系统弹层）盖住的候选；候选存在但全被盖住时明确拒绝。
func (document desktopHierarchyDocument) visibleCandidates(
	candidates []RawCandidate,
	width, height int,
) ([]RawCandidate, error) {
	if len(document.occluders) == 0 || len(candidates) == 0 {
		return candidates, nil
	}
	visible := make([]RawCandidate, 0, len(candidates))
	for _, candidate := range candidates {
		x, y := pixelPoint(candidate.Point, width, height)
		covered := false
		for _, window := range document.occluders {
			covered = covered || x >= window.Left && x < window.Right && y >= window.Top && y < window.Bottom
		}
		if !covered {
			visible = append(visible, candidate)
		}
	}
	if len(visible) == 0 {
		return nil, NewError(CodeCandidateInvalid)
	}
	return visible, nil
}

func pixelPoint(point NormalizedPoint, width, height int) (int, int) {
	clamp := func(value float64, limit int) int {
		return max(0, min(limit-1, int(math.Round(value*float64(limit)))))
	}
	return clamp(point.X, width), clamp(point.Y, height)
}

// displayActionPort 对虚拟屏执行一次已取证的动作；执行前的复核与执行后的变化检查由调用它的服务完成。
type displayActionPort struct{ target DisplayTarget }

func (port displayActionPort) ExecuteAttestedVisualAction(
	ctx context.Context,
	request AttestedActionPortRequest,
) (AttestedActionPortResult, error) {
	zero, one := 0, 1
	reject := func(code Code) (AttestedActionPortResult, error) {
		return AttestedActionPortResult{CommitStatus: ActionCommitNotCommitted, ActionCommits: &zero, ErrorCode: code}, nil
	}
	screen := request.Observation.Screen
	if screen.Rotation != 0 || screen.Width <= 0 || screen.Height <= 0 {
		return reject(CodeScreenInvalid)
	}
	duration := request.Action.DurationMS
	var err error
	switch request.Action.Type {
	case VisualActionTap:
		x, y := pixelPoint(request.Candidate.Point, screen.Width, screen.Height)
		_, err = port.target.Input.Tap(ctx, request.DeviceSerial, x, y)
	case VisualActionLongClick:
		if duration == 0 {
			duration = displayLongPressMS
		}
		// 低于系统长按阈值会退化成普通点击，明确拒绝而不是悄悄改时长。
		if duration < 300 {
			return reject(CodeActionFailed)
		}
		x, y := pixelPoint(request.Candidate.Point, screen.Width, screen.Height)
		_, err = port.target.Input.LongPress(ctx, request.DeviceSerial, x, y, duration)
	case VisualActionSwipe:
		if duration == 0 {
			duration = displaySwipeMS
		}
		start, end := swipeWithin(request.Candidate.Bounds, request.Action.Direction)
		x1, y1 := pixelPoint(start, screen.Width, screen.Height)
		x2, y2 := pixelPoint(end, screen.Width, screen.Height)
		_, err = port.target.Input.Swipe(ctx, request.DeviceSerial, x1, y1, x2, y2, duration)
	default:
		return reject(CodeActionNotAuthorized)
	}
	if err != nil {
		// 命令失败时无法判断系统是否已经收到触摸，不能声称没有提交。
		return AttestedActionPortResult{}, NewAttestedActionPortError(ActionCommitUnknown, CodeActionCommitUnknown, err)
	}
	return AttestedActionPortResult{
		CommitStatus:  ActionCommitCommitted,
		ActionCommits: &one,
		Verified:      true,
		Route:         displayActionRoute,
		Screen: AttestedScreenEvidence{
			NaturalWidth:  screen.Width,
			NaturalHeight: screen.Height,
			DensityDPI:    port.target.DensityDPI,
			Window:        PixelBounds{Right: screen.Width, Bottom: screen.Height},
		},
	}, nil
}

// swipeWithin 与 App 侧同一口径：在候选区域内沿方向从 20%/80% 处滑到对侧，不越出目标。
func swipeWithin(bounds NormalizedBounds, direction VisualSwipeDirection) (NormalizedPoint, NormalizedPoint) {
	at := func(x, y float64) NormalizedPoint {
		return NormalizedPoint{
			X: bounds.Left + (bounds.Right-bounds.Left)*x,
			Y: bounds.Top + (bounds.Bottom-bounds.Top)*y,
		}
	}
	switch direction {
	case VisualSwipeUp:
		return at(0.5, 0.8), at(0.5, 0.2)
	case VisualSwipeDown:
		return at(0.5, 0.2), at(0.5, 0.8)
	case VisualSwipeLeft:
		return at(0.8, 0.5), at(0.2, 0.5)
	default:
		return at(0.2, 0.5), at(0.8, 0.5)
	}
}
