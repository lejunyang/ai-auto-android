package service

// 功能用途：为视觉候选与原子视觉动作提供一块虚拟屏的取证来源与定向输入，先核对归属，失败时绝不改用主屏。

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"regexp"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/protocol"
	"github.com/lejunyang/ai-auto-android/internal/visual"
)

// windowIDPattern 只匹配窗口标签自身的 id；属性值里的尖括号与引号都已转义，不会误伤文字。
var windowIDPattern = regexp.MustCompile(`(<window\b[^>]*?) id="\d+"`)

// displayEvidence 把同一块虚拟屏的三类取证绑在一起：设备信息、按显示的层级与 helper 取帧。
type displayEvidence struct {
	service *Service
	target  DirectBackend
	id      int
}

func (e displayEvidence) DeviceInfo(ctx context.Context, device string) (protocol.Device, error) {
	return e.service.GetDevice(ctx, device)
}

// Hierarchy 去掉窗口的 id 属性后再计算摘要：uiautomator 每次读取都重新编号窗口，
// 不去掉就会把静止界面判成漂移，也会让“动作后有变化”的复核永远成立。
func (e displayEvidence) Hierarchy(ctx context.Context, device string) (adb.Hierarchy, error) {
	hierarchy, err := e.target.Hierarchy(ctx, device)
	if err != nil {
		return adb.Hierarchy{}, err
	}
	hierarchy.XML = windowIDPattern.ReplaceAllString(hierarchy.XML, "$1")
	sum := sha256.Sum256([]byte(hierarchy.XML))
	hierarchy.SHA256 = hex.EncodeToString(sum[:])
	hierarchy.Bytes = len(hierarchy.XML)
	return hierarchy, nil
}

func (e displayEvidence) Screenshot(ctx context.Context, device string) (adb.Screenshot, error) {
	return e.service.displays.Capture(ctx, device, e.id)
}

// VisualDisplay 只接受 helper 拥有的正编号屏。主屏的视觉动作仍须省略编号并经 App Bridge 执行，
// 否则显式 0 会成为绕过 App 白名单与触摸归因的入口。
func (s *Service) VisualDisplay(ctx context.Context, device string, displayID int) (visual.DisplayTarget, error) {
	if err := adb.ValidateSerial(device); err != nil {
		return visual.DisplayTarget{}, err
	}
	if displayID <= 0 {
		return visual.DisplayTarget{}, apperr.New(apperr.CodeDisplayNotFound, "Visual tools accept positive helper-owned display IDs only; omit displayId for the primary display.", false, nil)
	}
	target, err := s.targetDisplay(ctx, device, displayID)
	if err != nil {
		return visual.DisplayTarget{}, err
	}
	list, err := s.displays.List(ctx, device)
	if err != nil {
		return visual.DisplayTarget{}, err
	}
	for _, screen := range list.Displays {
		if screen.DisplayID == displayID {
			return visual.DisplayTarget{
				Backend:    displayEvidence{service: s, target: target, id: displayID},
				Input:      target,
				DensityDPI: screen.DPI,
			}, nil
		}
	}
	return visual.DisplayTarget{}, apperr.New(apperr.CodeDisplayNotFound, "Display is not owned by this helper.", false, map[string]any{"displayId": displayID})
}
