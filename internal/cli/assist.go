package cli

// 功能用途：为 assist 保留一行启动公告，按启动和运行阶段选择诊断输出通道，并为虚拟屏注入已建立的 Bridge 会话。

import (
	"context"
	"fmt"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/assist"
	"github.com/lejunyang/ai-auto-android/internal/output"
)

func (a *App) runAssist(ctx context.Context, requestID string, started time.Time, args []string, compact bool) int {
	options, err := assist.ParseOptions(args)
	announced := false
	if err == nil {
		var path string
		path, err = a.Locator.Resolve()
		if err == nil {
			client := adb.NewClient(path, a.Executor)
			if options.Display > 0 {
				// 只复用已建立的 Bridge 会话写虚拟屏中文；拿不到会话存储时保持 ASCII，不阻止查看。
				if service, bridgeErr := a.bridgeService(client); bridgeErr == nil {
					options.Bridge = service
				}
			}
			announced, err = assist.Serve(ctx, options, client, a.Stdin, a.Stdout, a.Stderr)
		}
	}
	if err == nil {
		return apperr.ExitSuccess
	}
	if announced {
		_, _ = fmt.Fprintf(a.Stderr, "assist: %v\n", err)
	} else if writeErr := output.Write(a.Stdout, output.Failure(requestID, started, err), compact); writeErr != nil {
		_, _ = fmt.Fprintf(a.Stderr, "write output: %v\n", writeErr)
		return apperr.ExitInternal
	}
	return apperr.ExitCode(err)
}
