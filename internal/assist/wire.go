// Package assist 提供浏览器的 Android 实时画面和人工输入通道。
package assist

import (
	"encoding/binary"
	"time"
)

const (
	jpegCodec   = "jpeg"
	videoCodec  = "h264"
	frameHeader = "aad-frame/1"
)

type deviceInfo struct {
	Serial string `json:"serial"`
	Model  string `json:"model"`
	// DisplayID 区分主屏（0）与 helper 虚拟屏会话，宿主据此标注画面来源。
	DisplayID int `json:"displayId"`
	// LiveTouch 表示按下、移动、抬起实时转发到虚拟屏；false 时松手后才合成手势。
	LiveTouch bool `json:"liveTouch"`
	// UnicodeText 表示虚拟屏上的中文等非 ASCII 文字经 App 无障碍服务插入；false 时只支持 ASCII。
	UnicodeText bool `json:"unicodeText"`
	// MultiTouch 表示跟手模式可以同时转发第二根手指（`touch` 消息，pointer 1），用于捏合等双指手势。
	MultiTouch bool `json:"multiTouch"`
	// Audio 表示操作员用 --audio 开启了该虚拟屏的声音转发；查看页据此显示声音开关，默认不播放。
	Audio    bool `json:"audio"`
	Width    int  `json:"width"`
	Height   int  `json:"height"`
	Rotation int  `json:"rotation"`
}

type message map[string]any

// encodeFrame 写入与宿主共享的固定长度大端头，后面紧跟单张 JPEG 或单个视频访问单元。
func encodeFrame(codec byte, key bool, width, height int, elapsed time.Duration, payload []byte) []byte {
	const header = 24
	data := make([]byte, header+len(payload))
	data[0], data[1] = 1, codec
	if key {
		data[2] = 1
	}
	binary.BigEndian.PutUint32(data[4:], uint32(width))
	binary.BigEndian.PutUint32(data[8:], uint32(height))
	binary.BigEndian.PutUint16(data[12:], header)
	binary.BigEndian.PutUint64(data[16:], uint64(elapsed.Milliseconds()))
	copy(data[header:], payload)
	return data
}
