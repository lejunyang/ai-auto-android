package service

// 测试用途：验证定屏回放的前后归属校验，确保关屏时保留已执行步骤和停步位置。

import (
	"context"
	"encoding/json"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type replayDisplayBridge struct {
	*fakeBridge
	helper *fakeDisplays
	ids    []int
	closed bool
}

func (b *replayDisplayBridge) DisplayReplay(_ context.Context, _ string, id int, script string) (json.RawMessage, error) {
	b.ids = append(b.ids, id)
	if b.closed {
		b.helper.err = apperr.New(apperr.CodeDisplayNotFound, "closed", false, nil)
	}
	b.replayScript = script
	return b.replay, nil
}

func TestReplayRecordingDisplayOwnershipAndNoFallback(t *testing.T) {
	ctx := context.Background()
	id := 7
	const script = "123e4567-e89b-42d3-a456-426614174000"
	req := ReplayRecordingRequest{Device: "SERIAL", ScriptID: script, DisplayID: &id}
	legacy := &fakeBridge{replay: json.RawMessage(`{
		"scriptId":"` + script + `","succeeded":true,"steps":[{"stepId":"click","status":"succeeded","attempts":1}]
	}`)}
	helper := &fakeDisplays{}
	s := NewWithDisplays(nil, helper, legacy)
	if _, err := s.ReplayRecording(ctx, req); apperr.Protocol(err).Code != apperr.CodeCapabilityMissing || legacy.callCount != 0 {
		t.Fatalf("legacy bridge: err=%v calls=%d", err, legacy.callCount)
	}
	b := &replayDisplayBridge{fakeBridge: legacy, helper: helper}
	s.bridge = b
	helper.requires = 0
	result, err := s.ReplayRecording(ctx, req)
	if err != nil || !result.Succeeded || result.Device != req.Device || helper.requires != 2 ||
		len(b.ids) != 1 || b.ids[0] != id || b.replayScript != script || legacy.callCount != 0 {
		t.Fatalf("result=%+v err=%v checks=%d ids=%v legacy=%d", result, err, helper.requires, b.ids, legacy.callCount)
	}
	// 回放成功后归属消失，错误中仍应保留已完成的真实报告。
	b.closed = true
	_, err = s.ReplayRecording(ctx, req)
	assertCode(t, err, apperr.CodeDisplayNotFound)
	post := apperr.Protocol(err).Details["report"].(ReplayRecordingResult)
	if !post.Succeeded || len(post.Steps) != 1 || post.Steps[0].StepID != "click" || helper.requires != 4 {
		t.Fatalf("post=%+v checks=%d", post, helper.requires)
	}
	_, err = s.ReplayRecording(ctx, req)
	assertCode(t, err, apperr.CodeDisplayNotFound)
	if helper.requires != 5 || len(b.ids) != 2 || legacy.callCount != 0 {
		t.Fatalf("closed screen reached a replay: checks=%d ids=%v legacy=%d", helper.requires, b.ids, legacy.callCount)
	}
}

func TestReplayRecordingDisplayFailureKeepsStepReport(t *testing.T) {
	const script = "123e4567-e89b-42d3-a456-426614174000"
	for _, code := range []string{"DISPLAY_NOT_FOUND", "DEVICE_LOCKED", "CAPABILITY_UNAVAILABLE", "ACTION_NOT_ALLOWED"} {
		helper := &fakeDisplays{}
		raw := json.RawMessage(`{
			"scriptId":"` + script + `","succeeded":false,"steps":[
				{"stepId":"click","status":"succeeded","attempts":1},
				{"stepId":"wait","status":"failed","errorCode":"` + code + `","message":"stopped"}
			]
		}`)
		b := &replayDisplayBridge{fakeBridge: &fakeBridge{replay: raw}, helper: helper, closed: code == "DISPLAY_NOT_FOUND"}
		s := NewWithDisplays(nil, helper, b)
		id := 7
		_, err := s.ReplayRecording(context.Background(), ReplayRecordingRequest{Device: "SERIAL", ScriptID: script, DisplayID: &id})
		assertCode(t, err, code)
		details := apperr.Protocol(err).Details
		report := details["report"].(ReplayRecordingResult)
		if details["stepId"] != "wait" || details["displayId"] != id || report.Succeeded || len(report.Steps) != 2 ||
			report.Steps[0].Attempts != 1 || report.Steps[1].Message != "stopped" ||
			helper.requires != 2 || len(b.ids) != 1 || b.callCount != 0 {
			t.Fatalf("details=%v checks=%d ids=%v legacy=%d", details, helper.requires, b.ids, b.callCount)
		}
	}
}
