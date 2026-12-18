package service

// 测试用途：验证层级观察附带界面代号，动作带代号时先重读层级，界面变化即拒绝且不执行。

import (
	"context"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

type hierarchyDirect struct {
	fakeDirect
	xml string
}

func (h *hierarchyDirect) Hierarchy(context.Context, string) (adb.Hierarchy, error) {
	return adb.Hierarchy{XML: h.xml, Bytes: len(h.xml)}, nil
}

const generationScreen = `<hierarchy><node package="com.example" class="android.widget.Button" text="OK" bounds="[0,0][10,10]"/></hierarchy>`

func TestActionWithMatchingGenerationRuns(t *testing.T) {
	direct := &hierarchyDirect{xml: generationScreen}
	s := New(direct, nil)
	observed, err := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveHierarchy})
	if err != nil || !adb.ValidGeneration(observed.Generation) {
		t.Fatalf("observed = %+v, %v", observed, err)
	}
	if _, err := s.ExecuteAction(context.Background(), ActionRequest{Device: "SERIAL", Action: ActionTap, X: 5, Y: 5, ExpectGeneration: observed.Generation}); err != nil {
		t.Fatal(err)
	}
	if direct.tapX != 5 {
		t.Fatal("tap did not run")
	}
}

func TestActionWithStaleGenerationIsRefused(t *testing.T) {
	direct := &hierarchyDirect{xml: generationScreen}
	s := New(direct, nil)
	observed, _ := s.Observe(context.Background(), ObserveRequest{Device: "SERIAL", Kind: ObserveHierarchy})
	direct.xml = `<hierarchy><node package="com.example" class="android.widget.Button" text="Delete" bounds="[0,0][10,10]"/></hierarchy>`
	_, err := s.ExecuteAction(context.Background(), ActionRequest{Device: "SERIAL", Action: ActionTap, X: 5, Y: 5, ExpectGeneration: observed.Generation})
	if apperr.Protocol(err).Code != apperr.CodeObservationStale || direct.callCount != 0 {
		t.Fatalf("err=%v calls=%d", err, direct.callCount)
	}
	_, err = s.ExecuteAction(context.Background(), ActionRequest{Device: "SERIAL", Action: ActionTap, X: 5, Y: 5, ExpectGeneration: "bogus"})
	if apperr.Protocol(err).Code != apperr.CodeInvalidArgument || direct.callCount != 0 {
		t.Fatalf("err=%v calls=%d", err, direct.callCount)
	}
}
