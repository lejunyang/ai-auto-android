package cli

// 功能用途：解析仅电脑侧的显示管理命令，拒绝不支持的选项及主屏回退。

import (
	"context"
	"github.com/lejunyang/ai-auto-android/internal/service"
)

func parseDisplayOption(options map[string]string) (*int, error) {
	if _, ok := options["display"]; !ok {
		return nil, nil
	}
	id, err := parseIntegerOption(options, "display")
	if err != nil {
		return nil, err
	}
	if id < 0 || id > 2147483647 {
		return nil, usageError("display must be a non-negative display ID; 0 explicitly selects the primary display.")
	}
	return &id, nil
}

func (a *App) executeDisplay(ctx context.Context, automation service.Automation, args []string) (any, error) {
	if len(args) == 0 {
		return nil, usageError("Usage: aactl display start|status|stop|create|list|close|audio-probe --device SERIAL [options]; start [--virtual-camera], create [--allow-when-locked] [--virtual-audio], stop [--keep-camera-association], audio-probe --display N [--seconds 1..3]")
	}
	allowed := optionSet("device")
	required := []string{"device"}
	switch args[0] {
	case "start":
		allowed["helper"] = true
		allowed["virtual-camera"] = true
	case "stop":
		allowed["keep-camera-association"] = true
	case "status", "list":
	case "create":
		allowed["focus"] = true
		allowed["camera"] = true
		allowed["allow-when-locked"] = true
		allowed["virtual-audio"] = true
		for _, key := range []string{"width", "height", "dpi"} {
			allowed[key] = true
			required = append(required, key)
		}
	case "close":
		allowed["display"] = true
		required = append(required, "display")
	case "audio-probe":
		allowed["display"] = true
		allowed["seconds"] = true
		required = append(required, "display")
	default:
		return nil, usageError("Unknown display command.")
	}
	// 两个操作员布尔开关采用同一显式true规则，重复和非true值仍由解析器拒绝。
	args = append([]string(nil), args...)
	for i, value := range args {
		if (value == "--virtual-camera" && args[0] == "start") || (value == "--keep-camera-association" && args[0] == "stop") ||
			(value == "--allow-when-locked" && args[0] == "create") || (value == "--virtual-audio" && args[0] == "create") {
			args[i] = value + "=true"
		}
	}
	options, err := parseNamedOptions(args[1:], optionSpec{allowed: allowed, required: required})
	if err != nil {
		return nil, err
	}
	r := service.DisplayRequest{Command: args[0], Device: options["device"], Helper: options["helper"]}
	if value, exists := options["virtual-camera"]; exists {
		if value != "true" {
			return nil, usageError("Use --virtual-camera to explicitly enable camera support.")
		}
		r.VirtualCamera = true
	}
	if value, exists := options["keep-camera-association"]; exists {
		if value != "true" {
			return nil, usageError("Use --keep-camera-association only on display stop to retain the operator camera association.")
		}
		r.KeepCameraAssociation = true
	}
	if value, exists := options["allow-when-locked"]; exists {
		if value != "true" {
			return nil, usageError("Use --allow-when-locked to explicitly keep the display usable while the phone is locked.")
		}
		r.AllowWhenLocked = true
	}
	if value, exists := options["virtual-audio"]; exists {
		if value != "true" {
			return nil, usageError("Use --virtual-audio to explicitly create the display on a virtual device for audio forwarding.")
		}
		r.VirtualAudio = true
	}
	if r.Command == "audio-probe" {
		id, err := parseDisplayOption(options)
		if err != nil {
			return nil, err
		}
		r.DisplayID = *id
		if r.DisplayID == 0 {
			return nil, usageError("Audio is only captured from a positive helper-owned display ID, never the primary display.")
		}
		r.Seconds = 3
		if options["seconds"] != "" {
			if r.Seconds, err = parseIntegerOption(options, "seconds"); err != nil {
				return nil, err
			}
			if r.Seconds < 1 || r.Seconds > 3 {
				return nil, usageError("seconds must be 1..3.")
			}
		}
	}
	if r.Command == "create" {
		r.Camera = options["camera"]
		if r.Camera != "" && r.Camera != "back" {
			return nil, usageError("camera must be back.")
		}
		r.Focus = options["focus"]
		if r.Focus == "" {
			r.Focus = "isolated"
		}
		if r.Focus != "isolated" && r.Focus != "steal" {
			return nil, usageError("focus must be isolated or steal.")
		}
		for name, target := range map[string]*int{"width": &r.Width, "height": &r.Height, "dpi": &r.DPI} {
			value, err := parseIntegerOption(options, name)
			if err != nil {
				return nil, err
			}
			*target = value
		}
		if r.Width < 128 || r.Width > 2048 || r.Height < 128 || r.Height > 2048 || r.DPI < 72 || r.DPI > 640 {
			return nil, usageError("width/height must be 128..2048; dpi must be 72..640.")
		}
	}
	if r.Command == "close" {
		id, err := parseDisplayOption(options)
		if err != nil {
			return nil, err
		}
		r.DisplayID = *id
		if r.DisplayID == 0 {
			return nil, usageError("Only a positive helper-owned display ID can be closed.")
		}
	}
	display, ok := automation.(service.DisplayAutomation)
	if !ok {
		return nil, usageError("Virtual display management is unavailable in this service.")
	}
	return display.ManageDisplay(ctx, r)
}

// executeCamera 只接受操作员本机图片路径，MCP 不注册对应入口。
func (a *App) executeCamera(ctx context.Context, automation service.Automation, args []string) (any, error) {
	media := map[string]string{"set-image": "image", "set-video": "video"}
	if len(args) == 0 || media[args[0]] == "" {
		return nil, usageError("Usage: aactl camera set-image --device SERIAL --display N --image PATH | set-video --device SERIAL --display N --video PATH [--once]")
	}
	source := media[args[0]]
	allowed := optionSet("device", "display", source)
	args = append([]string(nil), args...)
	if source == "video" {
		allowed["once"] = true
		for i, value := range args {
			if value == "--once" {
				args[i] = "--once=true"
			}
		}
	}
	options, err := parseNamedOptions(args[1:], optionSpec{allowed: allowed, required: []string{"device", "display", source}})
	if err != nil {
		return nil, err
	}
	id, err := parseDisplayOption(options)
	if err != nil {
		return nil, err
	}
	if *id == 0 {
		return nil, usageError("Camera image or video requires a positive helper-owned display ID.")
	}
	if once, exists := options["once"]; exists && once != "true" {
		return nil, usageError("Use --once to play the video a single time and hold its last frame.")
	}
	display, ok := automation.(service.DisplayAutomation)
	if !ok {
		return nil, usageError("Virtual camera management is unavailable in this service.")
	}
	return display.ManageDisplay(ctx, service.DisplayRequest{Command: "camera." + args[0], Device: options["device"], DisplayID: *id,
		Image: options["image"], Video: options["video"], PlayOnce: options["once"] == "true"})
}
