package adb

// 功能用途：锁定人工查看会话选定的 ADB 传输，目标断开或身份变化时停止使用该会话。

import (
	"context"
	"strconv"
	"strings"
	"time"
	"unicode"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/process"
	"github.com/lejunyang/ai-auto-android/internal/protocol"
)

// AssistDevice 按显式 serial 查找会话目标，并核对它仍在线且传输编号未变。
func (c *Client) AssistDevice(ctx context.Context, serial string) (protocol.Device, error) {
	if err := ValidateSerial(serial); err != nil {
		return protocol.Device{}, err
	}
	devices, err := c.Devices(ctx)
	if err != nil {
		return protocol.Device{}, err
	}
	device, err := selectDevice(devices, serial)
	if err != nil {
		return protocol.Device{}, err
	}
	if err := ensureOnline(device); err != nil {
		return protocol.Device{}, err
	}
	if device.Connection.TransportID <= 0 ||
		(c.assistTransportID != 0 && device.Connection.TransportID != c.assistTransportID) {
		return protocol.Device{}, assistDeviceChanged()
	}
	return device, nil
}

// AssistHardwareSerial 读取已绑定设备的 ro.serialno，不可读取时返回空值以便会话回退到型号。
func (c *Client) AssistHardwareSerial(ctx context.Context, serial string) string {
	if c.assistTransportID <= 0 || ValidateSerial(serial) != nil {
		return ""
	}
	opts := process.Options{Timeout: time.Second, MaxOutput: 1024}
	result, err := c.run(ctx, []string{"-s", serial, "shell", "getprop", "ro.serialno"}, opts)
	if err != nil || result.OutputTruncated {
		return ""
	}
	value := strings.TrimSpace(string(result.Stdout))
	if strings.EqualFold(value, "unknown") || strings.ContainsFunc(value, unicode.IsSpace) {
		return ""
	}
	return value
}

// ForAssist 将会话专用客户端绑定到已检查的传输 ID。
func (c *Client) ForAssist(device protocol.Device) *Client {
	copy := *c
	copy.assistTransportID = device.Connection.TransportID
	return &copy
}

func (c *Client) assistArgs(args []string) []string {
	if c.assistTransportID == 0 || len(args) < 2 || args[0] != "-s" {
		return args
	}
	bound := []string{"-s", args[1], "-t", strconv.Itoa(c.assistTransportID)}
	return append(bound, args[2:]...)
}

func assistDeviceChanged() error {
	return apperr.New(apperr.CodeDeviceUnreachable, "The selected ADB device transport is unavailable or changed.", false, nil)
}
