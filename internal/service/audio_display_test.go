package service

// 测试用途：验证声音屏创建与探针只走声音后端、参数原样传递，与摄像头互斥，以及后端不支持时明确报错。

import (
	"context"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

type audioDisplays struct {
	focusDisplays
	created, probed  int
	locked           bool
	probeID, seconds int
}

func (a *audioDisplays) CreateVirtualAudio(_ context.Context, _ string, _, _, _ int, _ string, allowWhenLocked bool) (vdisplay.Screen, error) {
	a.created++
	a.locked = allowWhenLocked
	return vdisplay.Screen{Audio: vdisplay.AudioRouteVirtualDevice}, nil
}
func (a *audioDisplays) AudioProbe(_ context.Context, _ string, id, seconds int) (vdisplay.AudioProbeResult, error) {
	a.probed++
	a.probeID, a.seconds = id, seconds
	return vdisplay.AudioProbeResult{DisplayID: id, Seconds: seconds}, nil
}

func TestAudioDisplayManagementRoutesToAudioBackend(t *testing.T) {
	f := &audioDisplays{}
	s := New(&fakeDirect{}, nil)
	s.displays = f
	if _, err := s.ManageDisplay(context.Background(), DisplayRequest{Command: "create", Device: "SERIAL", Width: 720, Height: 1280, DPI: 240, VirtualAudio: true, AllowWhenLocked: true}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.ManageDisplay(context.Background(), DisplayRequest{Command: "audio-probe", Device: "SERIAL", DisplayID: 7, Seconds: 2}); err != nil {
		t.Fatal(err)
	}
	if f.created != 1 || !f.locked || f.probed != 1 || f.probeID != 7 || f.seconds != 2 || f.calls != 0 {
		t.Fatalf("routing = %+v", f)
	}
	if _, err := s.ManageDisplay(context.Background(), DisplayRequest{Command: "create", Device: "SERIAL", VirtualAudio: true, Camera: "back"}); apperr.Protocol(err).Code != apperr.CodeInvalidArgument {
		t.Fatalf("camera err=%v", err)
	}
	plain := New(&fakeDirect{}, nil)
	plain.displays = &focusDisplays{}
	for _, r := range []DisplayRequest{
		{Command: "create", Device: "SERIAL", VirtualAudio: true},
		{Command: "audio-probe", Device: "SERIAL", DisplayID: 7, Seconds: 2},
	} {
		if _, err := plain.ManageDisplay(context.Background(), r); apperr.Protocol(err).Code != apperr.CodeUnsupportedAPI {
			t.Fatalf("%s err=%v", r.Command, err)
		}
	}
}
