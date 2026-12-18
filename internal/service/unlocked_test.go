package service

// 测试用途：验证锁屏挂机屏只经显式请求路由到专用后端，与摄像头互斥，后端缺失时拒绝，普通创建不受影响。

import (
	"context"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

type unlockedDisplays struct {
	DisplayBackend
	unlocked, plain int
}

func (f *unlockedDisplays) CreateUnlocked(context.Context, string, int, int, int, string) (vdisplay.Screen, error) {
	f.unlocked++
	return vdisplay.Screen{WhenLocked: "allow"}, nil
}
func (f *unlockedDisplays) Create(context.Context, string, int, int, int, string) (vdisplay.Screen, error) {
	f.plain++
	return vdisplay.Screen{}, nil
}

func TestUnlockedDisplayRouting(t *testing.T) {
	f := &unlockedDisplays{}
	s := New(&fakeDirect{}, nil)
	s.displays = f
	base := DisplayRequest{Command: "create", Device: "SERIAL", Width: 720, Height: 1280, DPI: 240}
	if _, err := s.ManageDisplay(context.Background(), base); err != nil || f.plain != 1 || f.unlocked != 0 {
		t.Fatalf("plain create: %v %+v", err, f)
	}
	locked := base
	locked.AllowWhenLocked = true
	if _, err := s.ManageDisplay(context.Background(), locked); err != nil || f.unlocked != 1 {
		t.Fatalf("unlocked create: %v %+v", err, f)
	}
	locked.Camera = "back"
	if _, err := s.ManageDisplay(context.Background(), locked); apperr.Protocol(err).Code != apperr.CodeInvalidArgument {
		t.Fatalf("camera combination: %v", err)
	}
	other := New(&fakeDirect{}, nil)
	other.displays = &fakeDisplays{}
	locked.Camera = ""
	if _, err := other.ManageDisplay(context.Background(), locked); apperr.Protocol(err).Code != apperr.CodeUnsupportedAPI {
		t.Fatalf("missing backend: %v", err)
	}
}
