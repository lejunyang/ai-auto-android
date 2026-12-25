package service

// 功能用途：为虚拟屏提供与主屏同源的语义快照（App Bridge 按显示读取窗口），并给快照计算界面代号，
// 供动作在执行前核对界面是否仍是调用方看到的那一版。

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"strconv"
	"strings"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

// semanticGenerationPrefix 标记语义快照的代号；与层级代号 h1- 不可互相比较。
const semanticGenerationPrefix = "s1-"

// systemUIPackage 是状态栏等系统界面，不参与代号，否则时钟走动就会让代号失效。
const systemUIPackage = "com.android.systemui"

// DisplaySnapshotBridge 是按显示读语义快照所需的 Bridge 子集；Bridge 实现没有它时虚拟屏 semantic 不可用。
type DisplaySnapshotBridge interface {
	DisplaySnapshot(ctx context.Context, device string, displayID, maxDepth int) (json.RawMessage, error)
}

// DisplaySemanticSnapshot 是某块屏上白名单窗口的语义快照，窗口按层级从上到下排列。
type DisplaySemanticSnapshot struct {
	DisplayID int              `json:"displayId"`
	Windows   []SemanticWindow `json:"windows"`
	MaxDepth  int              `json:"maxDepth"`
}

// SemanticWindow 是一个窗口及其节点树；layer 与 active 让调用方判断坐标会落在哪个窗口。
type SemanticWindow struct {
	WindowID int          `json:"windowId"`
	Kind     string       `json:"kind"`
	Layer    int          `json:"layer"`
	Active   bool         `json:"active"`
	Focused  bool         `json:"focused"`
	Bounds   Bounds       `json:"bounds"`
	Root     SemanticNode `json:"root"`
}

// observeDisplaySemantic 读取虚拟屏语义快照。正整数编号先核对 helper 归属，失败时不回退主屏。
func (s *Service) observeDisplaySemantic(ctx context.Context, r ObserveRequest) (ObserveResult, error) {
	if r.TargetPackage != "" {
		return ObserveResult{}, invalid("Virtual display semantic observation does not accept targetPackage; the app's allowlist applies.")
	}
	maxDepth := r.MaxDepth
	if maxDepth == 0 {
		maxDepth = defaultSnapshotDepth
	}
	if maxDepth < 1 || maxDepth > 100 {
		return ObserveResult{}, invalid("maxDepth must be between 1 and 100.")
	}
	if *r.DisplayID > 0 {
		if s.displays == nil {
			return ObserveResult{}, unavailable("virtual display observation")
		}
		if err := s.displays.RequireDisplay(ctx, r.Device, *r.DisplayID); err != nil {
			return ObserveResult{}, err
		}
	}
	bridge, ok := s.bridge.(DisplaySnapshotBridge)
	if s.bridge == nil || !ok {
		return ObserveResult{}, unavailable("display semantic observation")
	}
	raw, err := bridge.DisplaySnapshot(ctx, r.Device, *r.DisplayID, maxDepth)
	if err != nil {
		return ObserveResult{}, err
	}
	var snapshot DisplaySemanticSnapshot
	if err := json.Unmarshal(raw, &snapshot); err != nil || snapshot.DisplayID != *r.DisplayID {
		return ObserveResult{}, apperr.New(apperr.CodeProtocol, "The Android bridge returned an invalid display snapshot.", false, nil)
	}
	return ObserveResult{
		Device:          r.Device,
		Kind:            ObserveSemantic,
		Format:          "accessibility-windows",
		DisplaySnapshot: &snapshot,
		Generation:      SemanticGeneration(snapshot.Windows),
	}, nil
}

// SemanticGeneration 计算语义快照的界面代号：同一界面重复读取得到相同代号，
// 节点、文字、位置或选中状态任一变化时代号不同。焦点、可见性等易抖动字段与系统界面不参与。
func SemanticGeneration(windows []SemanticWindow) string {
	hash := sha256.New()
	write := func(parts ...string) {
		for _, part := range parts {
			hash.Write([]byte(part))
			hash.Write([]byte{0})
		}
	}
	var walk func(node SemanticNode)
	walk = func(node SemanticNode) {
		write("<", node.PackageName, node.ClassName, node.ResourceID, node.Text, node.ContentDescription,
			boundsKey(node.Bounds), strconv.FormatBool(node.State.Checked), strconv.FormatBool(node.State.Selected),
			strconv.FormatBool(node.State.Enabled))
		for _, child := range node.Children {
			walk(child)
		}
		write(">")
	}
	for _, window := range windows {
		if window.Root.PackageName == systemUIPackage {
			continue
		}
		write("window", window.Kind, boundsKey(window.Bounds))
		walk(window.Root)
	}
	return semanticGenerationPrefix + hex.EncodeToString(hash.Sum(nil))[:16]
}

// isSemanticGeneration 判断代号来自语义快照还是层级快照，决定核对时重新读哪一种。
func isSemanticGeneration(generation string) bool {
	return strings.HasPrefix(generation, semanticGenerationPrefix)
}

func boundsKey(b Bounds) string {
	return strconv.Itoa(b.Left) + "," + strconv.Itoa(b.Top) + "," + strconv.Itoa(b.Right) + "," + strconv.Itoa(b.Bottom)
}
