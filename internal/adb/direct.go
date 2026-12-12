package adb

// 功能用途：本文件实现无需 App Bridge 的截图、UI 层级和白名单输入动作。

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/xml"
	"errors"
	"fmt"
	"hash/crc32"
	"image/png"
	"io"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/output"
	"github.com/lejunyang/ai-auto-android/internal/process"
)

const (
	maxCoordinate       = 100000
	maxSwipeDurationMS  = 60000
	maxTextLength       = 10000
	maxScreenshotOutput = 32 * 1024 * 1024
	maxHierarchyOutput  = 8 * 1024 * 1024
)

var (
	pngSignature   = []byte{0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'}
	packagePattern = regexp.MustCompile(`^[A-Za-z][A-Za-z0-9_]*(?:\.[A-Za-z][A-Za-z0-9_]*)+$`)
	classPattern   = regexp.MustCompile(`^[A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)*$`)
	directText     = regexp.MustCompile(`^[A-Za-z0-9 @._+\-,:/]*$`)
)

// allowedKeys 是直连 ADB 允许发出的按键白名单。
//
// 通用键集合与协议的 uiPressKey 枚举对齐。POWER 仅用于绑定了传输的人工操作会话，
// 以保留普通 CLI 和 MCP 的按键边界。
var allowedKeys = map[string]string{
	"BACK":        "KEYCODE_BACK",
	"HOME":        "KEYCODE_HOME",
	"POWER":       "KEYCODE_POWER",
	"RECENTS":     "KEYCODE_APP_SWITCH",
	"ENTER":       "KEYCODE_ENTER",
	"TAB":         "KEYCODE_TAB",
	"ESCAPE":      "KEYCODE_ESCAPE",
	"SPACE":       "KEYCODE_SPACE",
	"DELETE":      "KEYCODE_DEL",
	"FORWARD_DEL": "KEYCODE_FORWARD_DEL",
	"DPAD_UP":     "KEYCODE_DPAD_UP",
	"DPAD_DOWN":   "KEYCODE_DPAD_DOWN",
	"DPAD_LEFT":   "KEYCODE_DPAD_LEFT",
	"DPAD_RIGHT":  "KEYCODE_DPAD_RIGHT",
	"DPAD_CENTER": "KEYCODE_DPAD_CENTER",
	"MOVE_HOME":   "KEYCODE_MOVE_HOME",
	"MOVE_END":    "KEYCODE_MOVE_END",
	"PAGE_UP":     "KEYCODE_PAGE_UP",
	"PAGE_DOWN":   "KEYCODE_PAGE_DOWN",
	"VOLUME_UP":   "KEYCODE_VOLUME_UP",
	"VOLUME_DOWN": "KEYCODE_VOLUME_DOWN",
	"VOLUME_MUTE": "KEYCODE_VOLUME_MUTE",
}

// SupportedKeys 返回直连通道接受的按键名称，供跨实现一致性测试比对。
//
// 返回副本而不是直接暴露 map：白名单是安全边界，拿到 map 的调用方可以改写它，
// 因此只给出快照。
func SupportedKeys() []string {
	keys := make([]string, 0, len(allowedKeys))
	for key := range allowedKeys {
		if key != "POWER" {
			keys = append(keys, key)
		}
	}
	return keys
}

// Screenshot 保存已验证 PNG 的原始字节和内容摘要。
type Screenshot struct {
	Bytes  []byte
	SHA256 string
}

// Hierarchy 保存已验证 UIAutomator XML 及其大小和摘要。
type Hierarchy struct {
	// Format 非空时标记带显示编号的窗口列表，与普通活动窗口树区分。
	Format string `json:"format,omitempty"`
	XML    string `json:"xml"`
	Bytes  int    `json:"sizeBytes"`
	SHA256 string `json:"sha256"`
}

// ActionResult 标识已执行类型化动作的目标设备和动作名称。
type ActionResult struct {
	Device string `json:"device"`
	Action string `json:"action"`
}

// Screenshot 从明确在线设备读取并完整校验 PNG 截图。
func (c *Client) Screenshot(ctx context.Context, serial string) (Screenshot, error) {
	if c.displayID != nil && *c.displayID > 0 {
		return Screenshot{}, apperr.New(apperr.CodeCapabilityMissing, "Virtual display screenshots require displayd capture.", false, nil)
	}
	if err := c.requireOnlineDevice(ctx, serial); err != nil {
		return Screenshot{}, err
	}
	return c.CapturePrimaryPNG(ctx, serial, c.probePrimaryDisplay(ctx, serial, false))
}

// CapturePrimaryPNG 以已解析的屏幕为目标抓取 PNG，供实时通道复用当前显示状态。
func (c *Client) CapturePrimaryPNG(ctx context.Context, serial string, screen PrimaryDisplay) (Screenshot, error) {
	if err := ValidateSerial(serial); err != nil {
		return Screenshot{}, err
	}
	args := []string{"-s", serial, "exec-out", "screencap", "-p"}
	if screen.PhysicalID != "" {
		if _, err := strconv.ParseUint(screen.PhysicalID, 10, 64); err != nil {
			return Screenshot{}, invalidField("displayId", "must be an unsigned physical display ID")
		}
		args = append(args, "-d", screen.PhysicalID)
	}
	// exec-out 合并远端 stderr。仅已确认单屏时保留原有 argv。
	if !screen.SinglePhysical {
		// 旧版 adb 会把各 exec-out 参数分别引用，重定向需要放入一条 shell 命令。
		args = append(args[:3], strings.Join(args[3:], " ")+" 2>/dev/null")
	}
	options := process.Options{
		Timeout:   20 * time.Second,
		MaxOutput: maxScreenshotOutput,
	}
	result, err := c.run(ctx, args, options)
	if err == nil && screen.SinglePhysical && !result.OutputTruncated &&
		!bytes.HasPrefix(result.Stdout, pngSignature) && bytes.Contains(result.Stdout, pngSignature) {
		// 屏幕探测与抓取之间可能发生切换，重新定位后取一张干净的 PNG。
		next := c.probePrimaryDisplay(ctx, serial, false)
		next.SinglePhysical = false
		return c.CapturePrimaryPNG(ctx, serial, next)
	}
	if err != nil {
		return Screenshot{}, err
	}
	if result.OutputTruncated || !validPNGStructure(result.Stdout) {
		return Screenshot{}, apperr.New(
			apperr.CodeActionFailed,
			"ADB returned an invalid or truncated PNG screenshot.",
			true,
			map[string]any{"device": serial},
		)
	}
	sum := sha256.Sum256(result.Stdout)
	return Screenshot{Bytes: result.Stdout, SHA256: hex.EncodeToString(sum[:])}, nil
}

// Hierarchy 使用每次调用独立的远端路径，并在 dump 失败或取消后也尝试清理。
func (c *Client) Hierarchy(ctx context.Context, serial string) (hierarchy Hierarchy, returnErr error) {
	if err := c.requireOnlineDevice(ctx, serial); err != nil {
		return Hierarchy{}, err
	}
	if c.displayID != nil {
		// AOSP Android11/API30 首次解析 --windows；帮助文本未列出它，不能用 help 判能力。
		sdk, err := c.run(ctx, []string{"-s", serial, "shell", "getprop", "ro.build.version.sdk"}, process.Options{})
		api, parseErr := strconv.Atoi(strings.TrimSpace(string(sdk.Stdout)))
		if err != nil || sdk.OutputTruncated || parseErr != nil || api < 30 {
			return Hierarchy{}, apperr.New(apperr.CodeCapabilityMissing, "Display-window hierarchy requires a readable Android API level of 30+; refusing active-window fallback.", false, nil)
		}
	}
	requestID, err := output.RequestID()
	if err != nil {
		return Hierarchy{}, apperr.Wrap(apperr.CodeInternal, "Could not allocate a UI hierarchy path.", false, err)
	}
	// 仅由固定前缀和随机 UUID 组成，不接受调用方路径；隔离同设备的并发观察。
	hierarchyRemotePath := "/data/local/tmp/aactl-window-" + requestID + ".xml"
	defer func() {
		_, _ = c.run(context.WithoutCancel(ctx), []string{
			"-s", serial, "shell", "rm", "-f", hierarchyRemotePath,
		}, process.Options{Timeout: 5 * time.Second})
	}()
	dumpArgs := []string{"-s", serial, "shell", "uiautomator", "dump"}
	if c.displayID != nil {
		dumpArgs = append(dumpArgs, "--windows")
	}
	dumpArgs = append(dumpArgs, hierarchyRemotePath)
	_, err = c.run(ctx, dumpArgs, process.Options{Timeout: 20 * time.Second})
	if err != nil {
		return Hierarchy{}, err
	}

	result, err := c.run(ctx, []string{
		"-s", serial, "exec-out", "cat", hierarchyRemotePath,
	}, process.Options{Timeout: 10 * time.Second, MaxOutput: maxHierarchyOutput})
	if err != nil {
		// 保留分离stderr的形态；仅匹配本次UUID路径，超时/离线/权限失败及超限不改判。
		missing := strings.TrimSpace(string(result.Stderr)) == "cat: "+hierarchyRemotePath+": No such file or directory"
		var appError *apperr.Error
		if c.displayID != nil && !result.OutputTruncated && len(result.Stdout) <= maxHierarchyOutput && result.ExitCode == 1 && missing && errors.As(err, &appError) && appError.Code == apperr.CodeDeviceUnreachable {
			return Hierarchy{}, windowsUnavailable(*c.displayID)
		}
		return Hierarchy{}, err
	}
	if result.OutputTruncated || len(result.Stdout) > maxHierarchyOutput {
		return Hierarchy{}, apperr.New(
			apperr.CodeActionFailed,
			"ADB returned an invalid or truncated UI hierarchy.",
			true,
			map[string]any{"device": serial},
		)
	}
	// exec-out使用旧exec服务：cat的stderr并入stdout且退出0，不能按shell的退出码判断缺文件。
	// 仅精确识别本次UUID路径的完整ENOENT诊断；其它文本继续严格XML校验，未指定显示时不改变行为。
	if c.displayID != nil && result.ExitCode == 0 && strings.TrimSpace(string(result.Stderr)) == "" &&
		strings.TrimSpace(string(result.Stdout)) == "cat: "+hierarchyRemotePath+": No such file or directory" {
		return Hierarchy{}, windowsUnavailable(*c.displayID)
	}
	format := ""
	if c.displayID != nil {
		result.Stdout, err = selectDisplayWindows(result.Stdout, *c.displayID)
		if err != nil {
			return Hierarchy{}, err
		}
		format = "uiautomator-windows-xml"
	} else if !validHierarchyXML(result.Stdout) {
		return Hierarchy{}, apperr.New(apperr.CodeActionFailed, "ADB returned an invalid or truncated UI hierarchy.", true, map[string]any{"device": serial})
	}
	sum := sha256.Sum256(result.Stdout)
	return Hierarchy{
		Format: format,
		XML:    string(result.Stdout),
		Bytes:  len(result.Stdout),
		SHA256: hex.EncodeToString(sum[:]),
	}, nil
}

// Tap 在参数校验后向明确设备发送一次坐标点击。
func (c *Client) Tap(ctx context.Context, serial string, x, y int) (ActionResult, error) {
	if err := validatePoint(x, y); err != nil {
		return ActionResult{}, err
	}
	return c.inputAction(ctx, serial, "ui.tap", "tap", strconv.Itoa(x), strconv.Itoa(y))
}

// Swipe 在坐标和时长预算内向明确设备发送一次滑动。
func (c *Client) Swipe(
	ctx context.Context,
	serial string,
	startX, startY, endX, endY, durationMS int,
) (ActionResult, error) {
	if err := validatePoint(startX, startY); err != nil {
		return ActionResult{}, err
	}
	if err := validatePoint(endX, endY); err != nil {
		return ActionResult{}, err
	}
	if durationMS < 1 || durationMS > maxSwipeDurationMS {
		return ActionResult{}, invalidField("duration", fmt.Sprintf("must be between 1 and %d", maxSwipeDurationMS))
	}
	return c.inputAction(
		ctx,
		serial,
		"ui.swipe",
		"swipe",
		strconv.Itoa(startX),
		strconv.Itoa(startY),
		strconv.Itoa(endX),
		strconv.Itoa(endY),
		strconv.Itoa(durationMS),
	)
}

// Text 只接受受限 ASCII 文本并按 ADB input 规则编码空格。
func (c *Client) Text(ctx context.Context, serial, text string) (ActionResult, error) {
	if len(text) > maxTextLength {
		return ActionResult{}, invalidField("text", fmt.Sprintf("must be at most %d bytes", maxTextLength))
	}
	if !directText.MatchString(text) {
		// 这条限制来自 `adb shell input text` 本身：该命令把空格编码为 %s，
		// 整套转义只对 ASCII 可靠，非 ASCII 会被静默写错而不是报错。
		// 因此正则是对实现缺陷的诚实兜底——放宽它只会把明确拒绝变成静默错误。
		//
		// 错误信息必须指出可用路径，否则调用方只知道此路不通却不知道该走哪。
		// 桥侧 ui.setText 走无障碍 ACTION_SET_TEXT，参数为 CharSequence，
		// 不经 Shell 转义，任意 Unicode 都安全。
		return ActionResult{}, invalidField(
			"text",
			"contains characters that ADB input text cannot encode reliably; "+
				"direct ADB text accepts ASCII letters, numbers, spaces, and @._+-,:/. "+
				"For Chinese or any other non-ASCII text use the App Bridge instead: "+
				"aactl bridge set-text --device <serial> --text <value> --resource-id <id>",
		)
	}
	encoded := strings.ReplaceAll(text, " ", "%s")
	return c.inputAction(ctx, serial, "ui.setText", "text", encoded)
}

// Key 只执行预定义键值白名单中的全局或导航按键。
func (c *Client) Key(ctx context.Context, serial, key string) (ActionResult, error) {
	key = strings.ToUpper(key)
	keyCode, ok := allowedKeys[key]
	if !ok || (key == "POWER" && c.assistTransportID == 0) {
		return ActionResult{}, invalidField("key", "is not in the supported key allowlist")
	}
	return c.inputAction(ctx, serial, "ui.pressKey", "keyevent", keyCode)
}

// Launch 启动已校验包的 Launcher 入口或同包内明确 Activity。
func (c *Client) Launch(ctx context.Context, serial, packageName, activity string) (ActionResult, error) {
	if err := ValidatePackageName(packageName); err != nil {
		return ActionResult{}, err
	}
	component := ""
	if activity != "" {
		var err error
		component, err = validateActivity(packageName, activity)
		if err != nil {
			return ActionResult{}, err
		}
	}
	if err := c.requireOnlineDevice(ctx, serial); err != nil {
		return ActionResult{}, err
	}
	var args []string
	if activity == "" {
		args = []string{
			"-s", serial, "shell", "monkey",
			"-p", packageName, "-c", "android.intent.category.LAUNCHER", "1",
		}
	} else {
		args = []string{"-s", serial, "shell", "am", "start", "-W", "-n", component}
	}
	if c.displayID != nil {
		args = []string{"-s", serial, "shell", "am", "start", "-W", "--display", strconv.Itoa(*c.displayID)}
		if activity == "" {
			var err error
			component, err = c.resolveDisplayLauncher(ctx, serial, packageName)
			if err != nil {
				return ActionResult{}, err
			}
		}
		args = append(args, "-n", component)
	}
	if err := c.runAction(ctx, serial, args, process.Options{Timeout: 20 * time.Second}); err != nil {
		return ActionResult{}, err
	}
	return ActionResult{Device: serial, Action: "app.launch"}, nil
}

// resolveDisplayLauncher 避免虚拟设备上下文中的隐式Intent解析失败；固定--components去掉--brief可能附带的元数据。
// 不从多行中挑选、拼接或回退，只有单个同包组件才可成为后续显式启动参数。
func (c *Client) resolveDisplayLauncher(ctx context.Context, serial, packageName string) (string, error) {
	r, err := c.run(ctx, []string{"-s", serial, "shell", "cmd", "package", "resolve-activity", "--brief", "--components", "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", packageName}, process.Options{Timeout: 10 * time.Second, MaxOutput: 1024})
	failed := func() error {
		return apperr.New(apperr.CodeActionFailed, "Cannot resolve a single same-package launcher component for the requested display; no activity was started and no primary-display fallback was attempted.", false, map[string]any{"package": packageName, "displayId": *c.displayID})
	}
	if err != nil {
		if r.ExitCode > 0 {
			return "", failed()
		}
		return "", err
	}
	if r.OutputTruncated || len(r.Stdout) > 1024 || len(r.Stderr) != 0 {
		return "", failed()
	}
	component := strings.TrimSuffix(string(r.Stdout), "\n")
	component = strings.TrimSuffix(component, "\r")
	if strings.ContainsAny(component, "\r\n\t ") || strings.Count(component, "/") != 1 {
		return "", failed()
	}
	validated, err := validateActivity(packageName, component)
	if err != nil || validated != component {
		return "", failed()
	}
	return component, nil
}

// Stop 对已校验包执行 force-stop，不接受任意 Shell 片段。
func (c *Client) Stop(ctx context.Context, serial, packageName string) (ActionResult, error) {
	if err := ValidatePackageName(packageName); err != nil {
		return ActionResult{}, err
	}
	if err := c.requireOnlineDevice(ctx, serial); err != nil {
		return ActionResult{}, err
	}
	if err := c.runAction(ctx, serial, []string{
		"-s", serial, "shell", "am", "force-stop", packageName,
	}, process.Options{}); err != nil {
		return ActionResult{}, err
	}
	return ActionResult{Device: serial, Action: "app.stop"}, nil
}

func (c *Client) inputAction(
	ctx context.Context,
	serial string,
	action string,
	inputArgs ...string,
) (ActionResult, error) {
	if err := c.requireOnlineDevice(ctx, serial); err != nil {
		return ActionResult{}, err
	}
	args := []string{"-s", serial, "shell", "input"}
	if c.displayID != nil {
		args = append(args, "-d", strconv.Itoa(*c.displayID))
	}
	args = append(args, inputArgs...)
	if err := c.runAction(ctx, serial, args, process.Options{}); err != nil {
		return ActionResult{}, err
	}
	return ActionResult{Device: serial, Action: action}, nil
}

func (c *Client) runAction(
	ctx context.Context,
	serial string,
	args []string,
	options process.Options,
) error {
	result, err := c.run(ctx, args, options)
	if err == nil {
		return nil
	}
	if result.ExitCode <= 0 {
		return err
	}
	return apperr.New(
		apperr.CodeActionFailed,
		"ADB action command failed.",
		false,
		map[string]any{"device": serial, "exitCode": result.ExitCode},
	)
}

func (c *Client) requireOnlineDevice(ctx context.Context, serial string) error {
	if c.displayID != nil && (*c.displayID < 0 || *c.displayID > 2147483647) {
		return apperr.New(apperr.CodeDisplayNotFound, "Target must be 0 (primary) or a positive helper-owned virtual display ID.", false, nil)
	}
	if c.assistTransportID != 0 {
		_, err := c.AssistDevice(ctx, serial)
		return err
	}
	if err := ValidateSerial(serial); err != nil {
		return err
	}
	devices, err := c.Devices(ctx)
	if err != nil {
		return err
	}
	device, err := selectDevice(devices, serial)
	if err != nil {
		return err
	}
	return ensureOnline(device)
}

// ValidatePackageName 拒绝不符合 Android 包名语法或长度预算的输入。
func ValidatePackageName(packageName string) error {
	if len(packageName) > 255 || !packagePattern.MatchString(packageName) {
		return invalidField("package", "has an invalid Android package name")
	}
	return nil
}

func validateActivity(packageName, activity string) (string, error) {
	if len(activity) > 512 {
		return "", invalidField("activity", "must be at most 512 bytes")
	}

	componentPackage, className, hasPackage := strings.Cut(activity, "/")
	if hasPackage {
		if componentPackage != packageName {
			return "", invalidField("activity", "must belong to the requested package")
		}
	} else {
		componentPackage = packageName
		className = activity
	}

	validClass := false
	if strings.HasPrefix(className, ".") {
		validClass = classPattern.MatchString(strings.TrimPrefix(className, "."))
	} else {
		validClass = strings.Contains(className, ".") && classPattern.MatchString(className)
	}
	if !validClass {
		return "", invalidField("activity", "has an invalid Android component format")
	}
	return componentPackage + "/" + className, nil
}

func validatePoint(x, y int) error {
	if x < 0 || x > maxCoordinate {
		return invalidField("x", fmt.Sprintf("must be between 0 and %d", maxCoordinate))
	}
	if y < 0 || y > maxCoordinate {
		return invalidField("y", fmt.Sprintf("must be between 0 and %d", maxCoordinate))
	}
	return nil
}

func validPNGStructure(data []byte) bool {
	if len(data) < len(pngSignature) || !bytes.Equal(data[:len(pngSignature)], pngSignature) {
		return false
	}
	if _, err := png.DecodeConfig(bytes.NewReader(data)); err != nil {
		return false
	}

	offset := len(pngSignature)
	sawIHDR := false
	sawPLTE := false
	sawIDAT := false
	idatClosed := false
	for {
		if len(data)-offset < 12 {
			return false
		}
		length := binary.BigEndian.Uint32(data[offset : offset+4])
		chunkEnd64 := uint64(offset) + 12 + uint64(length)
		if chunkEnd64 > uint64(len(data)) {
			return false
		}
		chunkEnd := int(chunkEnd64)
		dataEnd := chunkEnd - 4
		chunkType := data[offset+4 : offset+8]
		if !validPNGChunkType(chunkType) ||
			binary.BigEndian.Uint32(data[dataEnd:chunkEnd]) != crc32.ChecksumIEEE(data[offset+4:dataEnd]) {
			return false
		}

		switch string(chunkType) {
		case "IHDR":
			if sawIHDR || offset != len(pngSignature) || length != 13 {
				return false
			}
			sawIHDR = true
		case "PLTE":
			if !sawIHDR || sawPLTE || sawIDAT {
				return false
			}
			sawPLTE = true
		case "IDAT":
			if !sawIHDR || idatClosed {
				return false
			}
			sawIDAT = true
		case "IEND":
			return sawIHDR && sawIDAT && length == 0 && chunkEnd == len(data)
		default:
			if !sawIHDR || chunkType[0] >= 'A' && chunkType[0] <= 'Z' {
				return false
			}
		}
		if sawIDAT && string(chunkType) != "IDAT" {
			idatClosed = true
		}
		offset = chunkEnd
	}
}

func validPNGChunkType(chunkType []byte) bool {
	for index, character := range chunkType {
		if character < 'A' || character > 'Z' && character < 'a' || character > 'z' {
			return false
		}
		if index == 2 && character >= 'a' && character <= 'z' {
			return false
		}
	}
	return true
}

func validHierarchyXML(data []byte) bool {
	decoder := xml.NewDecoder(bytes.NewReader(data))
	foundRoot := false
	depth := 0
	for {
		token, err := decoder.Token()
		if err != nil {
			if err == io.EOF {
				return foundRoot && depth == 0
			}
			return false
		}
		switch value := token.(type) {
		case xml.StartElement:
			if depth == 0 {
				if foundRoot {
					return false
				}
				start := value
				if start.Name.Local != "hierarchy" {
					return false
				}
				foundRoot = true
			}
			depth++
		case xml.EndElement:
			if depth == 0 {
				return false
			}
			depth--
		case xml.CharData:
			if depth == 0 && len(bytes.TrimSpace(value)) != 0 {
				return false
			}
		}
	}
}

func invalidField(field, reason string) error {
	return apperr.New(
		apperr.CodeInvalidArgument,
		fmt.Sprintf("%s %s.", field, reason),
		false,
		map[string]any{"field": field},
	)
}
