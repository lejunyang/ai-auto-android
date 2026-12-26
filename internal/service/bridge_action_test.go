package service

// 测试用途：验证动作前后归属、两类代号重读、关闭竞态与旧服务的拒绝行为。

import (
	"context"
	"encoding/json"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type actionDisplayBridge struct {
	*displaySnapshotBridge
	helper     *fakeDisplays
	closeAfter bool
	ids        []int
}

func (b *actionDisplayBridge) DisplayAction(_ context.Context, _ string, id int, _ json.RawMessage) (json.RawMessage, error) {
	b.ids = append(b.ids, id)
	if b.closeAfter {
		b.helper.err = apperr.New(apperr.CodeDisplayNotFound, "closed", false, nil)
	}
	return json.RawMessage(`{"matched":true}`), nil
}

func TestBridgeDisplayActionChecksOwnershipAndRechecksAfterClose(t *testing.T) {
	ctx := context.Background()
	id := 7
	options := BridgeActionOptions{DisplayID: &id}
	action := json.RawMessage(`{"type":"ui.click","params":{}}`)
	s, snapshot, helper, main, _ := semanticService(semanticScreen)
	if _, err := options.Execute(ctx, s, "SERIAL", action); apperr.Protocol(err).Code != apperr.CodeCapabilityMissing {
		t.Fatalf("legacy bridge: %v", err)
	}
	backend := &actionDisplayBridge{displaySnapshotBridge: snapshot, helper: helper, closeAfter: true}
	s.bridge = backend
	helper.requires = 0
	for _, wantChecks := range []int{2, 3} {
		result, err := options.Execute(ctx, s, "SERIAL", action)
		if result != nil || apperr.Protocol(err).Code != apperr.CodeDisplayNotFound || helper.requires != wantChecks ||
			len(backend.ids) != 1 || backend.ids[0] != id || main.callCount != 0 {
			t.Fatalf("result=%s err=%v checks=%d ids=%v main=%d", result, err, helper.requires, backend.ids, main.callCount)
		}
	}
}

func TestBridgeDisplayActionGenerationBindsBothRoutes(t *testing.T) {
	ctx := context.Background()
	id := 7
	for _, kind := range []string{ObserveSemantic, ObserveHierarchy} {
		s, snapshot, helper, main, _ := semanticService(semanticScreen)
		backend := &actionDisplayBridge{displaySnapshotBridge: snapshot, helper: helper}
		s.bridge = backend
		hierarchy := &hierarchyDirect{xml: generationScreen}
		s.displayTarget = func(id int) DirectBackend {
			if id != 7 {
				t.Fatalf("hierarchy display=%d", id)
			}
			return hierarchy
		}
		observed, err := s.Observe(ctx, ObserveRequest{Device: "SERIAL", Kind: kind, DisplayID: &id})
		if err != nil {
			t.Fatal(err)
		}
		options := BridgeActionOptions{DisplayID: &id, ExpectGeneration: observed.Generation}
		for _, run := range []func() (json.RawMessage, error){
			func() (json.RawMessage, error) {
				return options.Execute(ctx, s, "SERIAL", json.RawMessage(`{"type":"ui.click","params":{}}`))
			},
			func() (json.RawMessage, error) {
				return options.SetText(ctx, s, BridgeTextRequest{Device: "SERIAL", ResourceID: "input", Text: "中文"})
			},
		} {
			snapshot.raw, hierarchy.xml = semanticScreen, generationScreen
			backend.ids = nil
			if _, err := run(); err != nil || len(backend.ids) != 1 || backend.ids[0] != id {
				t.Fatalf("%s submit=%v err=%v", kind, backend.ids, err)
			}
			snapshot.raw = strings.Replace(semanticScreen, "OK", "Changed", 1)
			hierarchy.xml = strings.Replace(generationScreen, "OK", "Changed", 1)
			backend.ids = nil
			if _, err := run(); apperr.Protocol(err).Code != apperr.CodeObservationStale || len(backend.ids) != 0 || main.callCount != 0 {
				t.Fatalf("%s stale: submit=%v main=%d err=%v", kind, backend.ids, main.callCount, err)
			}
		}
	}
}
