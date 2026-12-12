package assist

// 功能用途：将 Windows 控制台中断传递给 CLI 会话清理逻辑。

import (
	"os"
	"syscall"
)

func shutdownSignals() []os.Signal { return []os.Signal{os.Interrupt, syscall.SIGTERM} }
