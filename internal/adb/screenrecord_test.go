package adb

// 测试用途：验证关闭录像时终止本地 adb 子进程，并仅对本段远端 PID 记录发起检查。

import (
	"bufio"
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/process"
)

func TestScreenRecordingCloseReapsLocalADBAndChecksOwnedPID(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("需要 POSIX 假 adb 和 kill(0) 检查")
	}
	path := filepath.Join(t.TempDir(), "adb")
	const script = `#!/bin/sh
printf '%s\n' "$$" "$6"
exec sleep 60
`
	if err := os.WriteFile(path, []byte(script), 0700); err != nil {
		t.Fatal(err)
	}
	executor := &fakeADB{
		results: []process.Result{{}, {}},
		errors:  []error{errors.New("temporary ADB failure"), nil},
	}
	client := NewClient(path, executor)
	client.assistTransportID = 31
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	recording, err := client.StartScreenRecording(ctx, "SERIAL", PrimaryDisplay{PhysicalID: "42"}, 640, 480, "4M")
	if err != nil {
		t.Fatal(err)
	}
	closed := false
	defer func() {
		if !closed {
			_ = recording.Close()
		}
	}()
	start := bufio.NewScanner(recording)
	if !start.Scan() {
		t.Fatal("missing mock pid", start.Err())
	}
	pid, err := strconv.Atoi(start.Text())
	if err != nil {
		t.Fatal(err)
	}
	if !start.Scan() {
		t.Fatal("missing mock command", start.Err())
	}
	command := start.Text()
	owner := regexp.MustCompile(`/data/local/tmp/aactl-assist-[0-9a-f]{32}\.pid`).FindString(command)
	if owner == "" || !strings.Contains(command, "screenrecord --output-format=h264 --bit-rate 4M --size 640x480 --time-limit 180 --display-id 42 -") {
		t.Fatalf("recording command %q", command)
	}
	err = recording.Close()
	closed = true
	if err == nil {
		t.Fatal("expected the first remote cleanup to fail")
	}
	proc, err := os.FindProcess(pid)
	if err == nil {
		defer proc.Release()
		err = proc.Signal(syscall.Signal(0))
	}
	if !errors.Is(err, os.ErrProcessDone) && !errors.Is(err, syscall.ESRCH) {
		t.Fatalf("adb %d still alive: %v", pid, err)
	}
	if err := recording.Close(); err != nil {
		t.Fatalf("retry remote cleanup: %v", err)
	}
	if len(executor.calls) != 2 {
		t.Fatalf("cleanup calls = %v", executor.calls)
	}
	args := executor.calls[0]
	assertArgs(t, executor.calls[1], args...)
	assertArgs(t, args[:5], "-s", "SERIAL", "-t", "31", "shell")
	if !strings.Contains(args[5], owner) || !strings.Contains(args[5], `"/proc/$pid/stat"`) ||
		!strings.Contains(args[5], `kill -KILL "$pid"`) {
		t.Fatalf("cleanup does not verify the specific recording: %q", args[5])
	}
}
