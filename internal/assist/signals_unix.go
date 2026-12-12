//go:build !windows

package assist

// 功能用途：处理 POSIX 中断和结束信号，触发人工查看会话的回收。

import (
	"os"
	"syscall"
)

func shutdownSignals() []os.Signal { return []os.Signal{os.Interrupt, syscall.SIGTERM} }
