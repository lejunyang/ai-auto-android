package adb

// 测试用途：本文件验证临时端口分配、精确转发清理及调用 ADB 前的参数校验。

import (
	"context"
	"errors"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/process"
)

func TestForwardUsesADBAllocatedEphemeralPort(t *testing.T) {
	fake := &fakeADB{
		results: []process.Result{
			{Stdout: []byte("List of devices attached\nSERIAL\tdevice usb:1-1\n")},
			{Stdout: []byte("41237\n")},
		},
		errors: []error{nil, nil},
	}

	forward, err := NewClient("/fake/adb", fake).Forward(context.Background(), "SERIAL", 38383)
	if err != nil {
		t.Fatalf("Forward() error = %v", err)
	}
	if forward.LocalPort != 41237 || forward.RemotePort != 38383 {
		t.Fatalf("forward = %#v", forward)
	}
	assertArgs(t, fake.calls[1], "-s", "SERIAL", "forward", "tcp:0", "tcp:38383")
}

func TestForwardRejectsInvalidAllocatedPort(t *testing.T) {
	fake := &fakeADB{
		results: []process.Result{
			{Stdout: []byte("List of devices attached\nSERIAL\tdevice usb:1-1\n")},
			{Stdout: []byte("not-a-port\n")},
		},
		errors: []error{nil, nil},
	}

	_, err := NewClient("/fake/adb", fake).Forward(context.Background(), "SERIAL", 38383)
	assertAppErrorCode(t, err, apperr.CodeProtocol)
}

func TestRemoveForwardUsesExactDeviceAndPort(t *testing.T) {
	fake := &fakeADB{results: []process.Result{{}}, errors: []error{nil}}

	err := NewClient("/fake/adb", fake).RemoveForward(context.Background(), "SERIAL", 41237)
	if err != nil {
		t.Fatalf("RemoveForward() error = %v", err)
	}
	assertArgs(t, fake.calls[0], "-s", "SERIAL", "forward", "--remove", "tcp:41237")
}

// 设备重启或 ADB 服务重启后转发已经消失，此时移除应视为完成；其余失败必须原样上报。
func TestRemoveForwardTreatsOnlyItsOwnMissingListenerAsRemoved(t *testing.T) {
	tests := []struct {
		name      string
		stderr    string
		truncated bool
		wantErr   bool
	}{
		{name: "missing listener", stderr: "adb.exe: error: listener 'tcp:41237' not found\r\n"},
		{name: "another port", stderr: "adb: error: listener 'tcp:4123' not found\n", wantErr: true},
		{name: "missing device", stderr: "adb: error: device 'SERIAL' not found\n", wantErr: true},
		{name: "unrelated failure", stderr: "adb: error: cannot connect to daemon\n", wantErr: true},
		{name: "truncated output", stderr: "adb: error: listener 'tcp:41237' not found\n", truncated: true, wantErr: true},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			fake := &fakeADB{
				results: []process.Result{{ExitCode: 1, Stderr: []byte(test.stderr), OutputTruncated: test.truncated}},
				errors:  []error{errors.New("exit status 1")},
			}
			err := NewClient("/fake/adb", fake).RemoveForward(context.Background(), "SERIAL", 41237)
			if !test.wantErr {
				if err != nil {
					t.Fatalf("RemoveForward() error = %v, want nil", err)
				}
				return
			}
			assertAppErrorCode(t, err, apperr.CodeDeviceUnreachable)
		})
	}
}

func TestForwardValidatesArgumentsBeforeADB(t *testing.T) {
	fake := &fakeADB{}
	client := NewClient("/fake/adb", fake)

	_, serialErr := client.Forward(context.Background(), "SERIAL;reboot", 38383)
	assertAppErrorCode(t, serialErr, apperr.CodeInvalidArgument)
	_, portErr := client.Forward(context.Background(), "SERIAL", 0)
	assertAppErrorCode(t, portErr, apperr.CodeInvalidArgument)

	if len(fake.calls) != 0 {
		t.Fatalf("ADB calls = %#v, want none", fake.calls)
	}
}
