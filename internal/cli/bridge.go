package cli

// 功能用途：本文件解析 Bridge 会话、语义观察和动作命令，并在 RPC 前完成参数校验。

import (
	"context"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/bridge"
	"github.com/lejunyang/ai-auto-android/internal/service"
)

func (a *App) executeBridge(
	ctx context.Context,
	client *adb.Client,
	automation service.Automation,
	args []string,
) (any, error) {
	if len(args) == 0 {
		return nil, usageError(
			"Usage: aactl bridge open|info|foreground|snapshot|windows|messages|set-text|ime-show|action|close [options]",
		)
	}
	rpc, err := a.bridgeService(client)
	if err != nil {
		return nil, err
	}
	switch args[0] {
	case "open":
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device", "code"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		code := options["code"]
		if code == "" {
			_, _ = fmt.Fprint(a.Stderr, "Desktop bridge code: ")
			code, err = readPairingCode(a.Stdin)
			if err != nil {
				return nil, err
			}
		}
		if err := adb.ValidatePairingCode(code); err != nil {
			return nil, err
		}
		return rpc.Open(ctx, options["device"], code)
	case "info":
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		return rpc.Info(ctx, options["device"])
	case "foreground":
		// 只读活动界面的包名与类名，不拉取节点树。
		// 自愈判断只需要"现在在哪"，而完整快照在深层界面上可能有数千节点。
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device", "package"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		targetPackage := options["package"]
		if targetPackage != "" {
			if err := adb.ValidatePackageName(targetPackage); err != nil {
				return nil, err
			}
		}
		return rpc.Foreground(ctx, options["device"], targetPackage)
	case "set-text":
		// 桥侧文本输入：走无障碍 ACTION_SET_TEXT，不经 ADB input text 的转义，
		// 因此支持中文与其它非 ASCII 文本。
		options, err := parseBridgeWriteOptions(args[0], args[1:])
		if err != nil {
			return nil, err
		}
		guard, err := bridgeActionGuard(options)
		if err != nil {
			return nil, err
		}
		return guard.SetText(ctx, automation, service.BridgeTextRequest{
			Device: options["device"], Text: options["text"], Package: options["package"],
			ResourceID: options["resource-id"], Description: options["description"], MatchText: options["match-text"],
		})
	case "windows":
		// 枚举可见窗口。对话框、输入法、分屏与画中画在多数场景下都不是活动窗口，
		// 只看 snapshot 的单根时它们的节点根本不在候选集合里。
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device", "package", "max-depth"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		targetPackage := options["package"]
		if targetPackage != "" {
			if err := adb.ValidatePackageName(targetPackage); err != nil {
				return nil, err
			}
		}
		maxDepth := 0
		if _, present := options["max-depth"]; present {
			maxDepth, err = parseIntegerOption(options, "max-depth")
			if err != nil {
				return nil, err
			}
		}
		return automation.BridgeWindows(ctx, options["device"], targetPackage, maxDepth)
	case "messages":
		// 读取已捕获的 Toast 与通知。每条带 eventTimeMs——没有时间戳就无法区分
		// 「这是刚才那次操作触发的」还是「十分钟前遗留的」。
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device", "toasts-only"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		toastsOnly := options["toasts-only"] == "true"
		return automation.BridgeTransientMessages(ctx, options["device"], toastsOnly)
	case "ime-show":
		// 聚焦当前输入控件。归桥通道而非 action 子命令：action 走直连，
		// 而 Android 没有「打开键盘」的 keycode，ime.show 只能走无障碍。
		//
		// 语义上限：成功只表示「已聚焦输入控件」，不表示键盘已显示。
		// 键盘通常随焦点出现，但那取决于输入法实现与当前焦点状态，
		// 无障碍侧既无法控制也无法查询。
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		return automation.BridgeImeShow(ctx, options["device"])
	case "snapshot":
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device", "package", "max-depth"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		targetPackage := options["package"]
		if targetPackage != "" {
			if err := adb.ValidatePackageName(targetPackage); err != nil {
				return nil, err
			}
		}
		maxDepth := 0
		if options["max-depth"] != "" {
			maxDepth, err = parseIntegerOption(options, "max-depth")
			if err != nil {
				return nil, err
			}
			if maxDepth < 1 || maxDepth > 100 {
				return nil, apperr.New(
					apperr.CodeInvalidArgument,
					"max-depth must be between 1 and 100.",
					false,
					map[string]any{"field": "max-depth"},
				)
			}
		}
		return rpc.Snapshot(ctx, options["device"], targetPackage, maxDepth)
	case "action":
		options, err := parseBridgeWriteOptions(args[0], args[1:])
		if err != nil {
			return nil, err
		}
		guard, err := bridgeActionGuard(options)
		if err != nil {
			return nil, err
		}
		var action json.RawMessage
		if options["stdin"] != "" {
			action, err = readStrictJSONObject(a.Stdin, bridge.MaxMessageBytes-1)
			if err != nil {
				return nil, err
			}
		} else {
			action = json.RawMessage(strings.TrimSpace(options["action"]))
			if len(action) == 0 || action[0] != '{' {
				return nil, usageError("Action must be one JSON object.")
			}
			if len(action)+1 > bridge.MaxMessageBytes {
				return nil, apperr.New(
					apperr.CodeMessageTooLarge,
					"Action exceeds the 1048576 byte bridge message limit.",
					false,
					nil,
				)
			}
		}
		defer clear(action)
		return guard.Execute(ctx, automation, options["device"], action)
	case "close":
		options, err := parseNamedOptions(args[1:], optionSpec{
			allowed:  optionSet("device"),
			required: []string{"device"},
		})
		if err != nil {
			return nil, err
		}
		return rpc.Close(ctx, options["device"])
	default:
		return nil, usageError(
			"Unknown bridge command. Supported commands: open, info, foreground, snapshot, set-text, action, close.",
		)
	}
}

func bridgeActionGuard(options map[string]string) (service.BridgeActionOptions, error) {
	id, err := parseDisplayOption(options)
	if err != nil {
		return service.BridgeActionOptions{}, err
	}
	expect := options["expect-generation"]
	if expect != "" && !adb.ValidGeneration(expect) {
		return service.BridgeActionOptions{}, usageError("Invalid --expect-generation.")
	}
	return service.BridgeActionOptions{DisplayID: id, ExpectGeneration: expect}, nil
}

// 两个动作入口共用缺值保护，解析错误不得回显内联动作或输入文本。
func parseBridgeWriteOptions(command string, args []string) (map[string]string, error) {
	var allowed map[string]bool
	var usage string
	switch command {
	case "action":
		allowed = optionSet("device", "action", "stdin", "display", "expect-generation")
		usage = "Usage: aactl bridge action --device SERIAL (--action JSON | --stdin) [--display N] [--expect-generation GENERATION] [--json]"
	case "set-text":
		allowed = optionSet("device", "text", "package", "resource-id", "description", "match-text", "display", "expect-generation")
		usage = "Usage: aactl bridge set-text --device SERIAL --text TEXT (--resource-id ID | --description DESC | --match-text TEXT) [--package PACKAGE] [--display N] [--expect-generation GENERATION] [--json]"
	default:
		return nil, usageError("Unknown bridge action command.")
	}
	options := make(map[string]string, len(allowed))
	for index := 0; index < len(args); index++ {
		argument := args[index]
		if !strings.HasPrefix(argument, "--") || argument == "--" {
			return nil, usageError(usage)
		}
		nameValue := strings.TrimPrefix(argument, "--")
		name, value, inline := strings.Cut(nameValue, "=")
		if !allowed[name] {
			return nil, usageError("Unknown bridge action option.")
		}
		if _, duplicate := options[name]; duplicate {
			return nil, usageError("Bridge action option was provided more than once.")
		}
		if name == "stdin" {
			if inline {
				return nil, usageError("--stdin does not accept a value.")
			}
			options[name] = "true"
			continue
		}
		if !inline {
			index++
			if index >= len(args) {
				return nil, usageError("Bridge action option requires a value.")
			}
			value = args[index]
			// 防止 --text 等缺值时吞掉定向条件。字面量仍可通过 --text=--display=7 传入。
			if flag, _, _ := strings.Cut(value, "="); flag == "--display" || flag == "--expect-generation" {
				return nil, usageError("A value is missing before a display or generation option. Use --name=value for literal text.")
			}
		}
		if value == "" {
			return nil, usageError("Bridge action option requires a non-empty value.")
		}
		options[name] = value
	}
	if options["device"] == "" ||
		command == "action" && (options["action"] == "") == (options["stdin"] == "") ||
		command == "set-text" && options["text"] == "" {
		return nil, usageError(usage)
	}
	if err := adb.ValidateSerial(options["device"]); err != nil {
		return nil, err
	}
	return options, nil
}

func (a *App) bridgeService(client *adb.Client) (*bridge.Service, error) {
	rpcClient := a.BridgeClient
	if rpcClient == nil {
		rpcClient = bridge.NewClient()
	}
	store := a.BridgeStore
	if store == nil {
		var err error
		store, err = bridge.DefaultSessionStore()
		if err != nil {
			return nil, err
		}
	}
	return bridge.NewService(client, rpcClient, store), nil
}
