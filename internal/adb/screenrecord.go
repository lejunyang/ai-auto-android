package adb

// 功能用途：管理设备端 screenrecord 的所有权，关闭时回收本地 ADB 和对应远端进程。

import (
	"context"
	"crypto/rand"
	"fmt"
	"io"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/process"
)

var recordingBitRate = regexp.MustCompile(`^[1-9][0-9]{0,8}[kKmM]?$\z`)

// ScreenRecordStream 是独立的 Annex B 数据源。Close 可以在读取结束前调用。
type ScreenRecordStream struct {
	io.Reader
	close func() error
}

// Close 回收本段录像的本地和远端进程。远端清理失败时可以再次调用。
func (r *ScreenRecordStream) Close() error { return r.close() }

// StartScreenRecording 启动最长 180 秒的录像，并在设备端记录 PID 和进程起始时刻。
func (c *Client) StartScreenRecording(ctx context.Context, serial string, screen PrimaryDisplay, width, height int, bitrate string) (*ScreenRecordStream, error) {
	if err := ValidateSerial(serial); err != nil {
		return nil, err
	}
	if c.assistTransportID == 0 || width <= 0 || height <= 0 || !recordingBitRate.MatchString(bitrate) {
		return nil, fmt.Errorf("invalid screenrecord options")
	}
	var nonce [16]byte
	if _, err := rand.Read(nonce[:]); err != nil {
		return nil, err
	}
	owner := fmt.Sprintf("/data/local/tmp/aactl-assist-%x.pid", nonce)
	args := []string{"-s", serial, "exec-out",
		fmt.Sprintf(`umask 077; start=$(cut -d ' ' -f 22 /proc/$$/stat) && echo "$$ $start" > %s && exec screenrecord`, owner),
		"--output-format=h264", "--bit-rate", bitrate, "--size", fmt.Sprintf("%dx%d", width, height), "--time-limit", "180",
	}
	if screen.PhysicalID != "" {
		if _, err := strconv.ParseUint(screen.PhysicalID, 10, 64); err != nil {
			return nil, err
		}
		args = append(args, "--display-id", screen.PhysicalID)
	}
	args = append(args, "-", "2>/dev/null")
	// 整条远端命令作为一个参数，兼容逐参数引用的旧版 adb exec-out。
	args = append(args[:3], strings.Join(args[3:], " "))
	cmd := exec.CommandContext(ctx, c.path, c.assistArgs(args)...)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		return nil, err
	}
	if err := cmd.Start(); err != nil {
		_ = stdout.Close()
		return nil, err
	}
	stopLocal := sync.OnceFunc(func() {
		_ = cmd.Process.Kill()
		_ = cmd.Wait()
	})
	return &ScreenRecordStream{Reader: stdout, close: func() error {
		stopLocal()
		// 清理独立于已取消的会话。起始时间与 PID 同时匹配才可杀进程，避免 PID 重用。
		cleanup, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		script := fmt.Sprintf(`owner=%s; if [ -f "$owner" ] && read pid start < "$owner"; then
			case "$pid:$start" in *[!0-9:]*|:*|*:) exit 1;; esac
			if [ "$(cut -d ' ' -f 22 "/proc/$pid/stat" 2>/dev/null)" = "$start" ]; then
				kill -KILL "$pid" 2>/dev/null || [ ! -d "/proc/$pid" ] || exit 1
			fi
		fi
		rm -f "$owner"`, owner)
		_, err := c.run(cleanup, []string{"-s", serial, "shell", script}, process.Options{})
		return err
	}}, nil
}
