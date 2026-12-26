package vdisplay

// 功能用途：提供虚拟屏声音转发的电脑端入口：建在虚拟设备上的声音屏、只报电平的探针，以及按包读取 Opus 的声音流。
//
// 这些入口只供 CLI 与 assist 使用；MCP 没有任何音频工具或参数。系统接口没有在设备上验证过，
// helper 报告的失败原样返回，不在这里换路线。

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"net"
	"strconv"
	"sync"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

// 声音路线：virtualDevice 用虚拟设备音频（屏须以 --virtual-audio 创建），playbackCapture 按该屏应用 uid 采集。
const (
	AudioRouteVirtualDevice   = "virtualDevice"
	AudioRoutePlaybackCapture = "playbackCapture"
	maxAudioPacket            = 16384
	maxProbeSeconds           = 3
)

// 声音包类型：编码器配置（OpusHead）、音频、结束。
const (
	AudioPacketConfig byte = 1
	AudioPacketAudio  byte = 2
	audioPacketEnd    byte = 3
)

// AudioPacket 是一个 Opus 包或编码器配置；PTS 为微秒。
type AudioPacket struct {
	Type    byte
	PTS     uint64
	Payload []byte
}

// AudioEnded 表示 helper 主动结束声音流，Reason 为 displayGone、locked、appsChanged 或 captureFailed。
type AudioEnded struct{ Reason string }

func (e *AudioEnded) Error() string { return "displayd audio stream ended: " + e.Reason }

// AudioStream 是一路正在进行的声音转发；Next 逐包读取，Close 断开连接并移除 forward。
type AudioStream struct {
	Route      string
	SampleRate int
	Channels   int

	client *Client
	serial string
	conn   net.Conn
	reader *bufio.Reader
	fwd    adb.Forward
	stop   func() bool

	mu     sync.Mutex
	closed bool
}

type audioHeader struct {
	DisplayID  int    `json:"displayId"`
	Codec      string `json:"codec"`
	SampleRate int    `json:"sampleRate"`
	Channels   int    `json:"channels"`
	Route      string `json:"route"`
	Packet     string `json:"packet"`
}

// AudioProbeRoute 是探针对一条路线的结论；Available 为 false 时 Code 与 Message 给出 helper 的原因。
type AudioProbeRoute struct {
	Route     string `json:"route"`
	Available bool   `json:"available"`
	Bytes     int    `json:"bytes,omitempty"`
	Peak      int    `json:"peak"`
	Apps      int    `json:"apps,omitempty"`
	Code      string `json:"code,omitempty"`
	Message   string `json:"message,omitempty"`
}

// AudioProbeResult 列出两条路线各自的结论；探针不保存、不转发声音。
type AudioProbeResult struct {
	DisplayID int               `json:"displayId"`
	Seconds   int               `json:"seconds"`
	Routes    []AudioProbeRoute `json:"routes"`
}

// ValidAudioRoute 校验调用方指定的路线；空串表示由 helper 按屏选择。
func ValidAudioRoute(route string) error {
	if route == "" || route == AudioRouteVirtualDevice || route == AudioRoutePlaybackCapture {
		return nil
	}
	return apperr.New(apperr.CodeInvalidArgument, "Audio route must be virtualDevice or playbackCapture.", false, map[string]any{"field": "route"})
}

// CreateVirtualAudio 创建建在虚拟设备上的虚拟屏，供虚拟设备音频转发；allowWhenLocked 同时开启锁屏挂机。
// 需要 helper 以 --virtual-camera 启动（伴生设备关联）。只供 CLI 使用。
func (c *Client) CreateVirtualAudio(ctx context.Context, serial string, width, height, dpi int, focus string, allowWhenLocked bool) (Screen, error) {
	focus, err := NormalizeFocus(focus)
	if err != nil {
		return Screen{}, err
	}
	if !dimensions(width, height, dpi) {
		return Screen{}, apperr.New(apperr.CodeInvalidArgument, "width/height must be 128..2048, dpi 72..640.", false, nil)
	}
	hello, err := c.Hello(ctx, serial)
	if err != nil {
		return Screen{}, err
	}
	if !hello.Capabilities["virtualAudio"] {
		return Screen{}, apperr.New(apperr.CodeUnsupportedAPI, "This helper cannot create virtual-device audio displays; it needs API 34+, a newer helper and a restart with aactl display start --virtual-camera.", false, nil)
	}
	if allowWhenLocked && !hello.Capabilities["unlockedDisplay"] {
		return Screen{}, apperr.New(apperr.CodeUnsupportedAPI, "This helper cannot keep displays usable while locked; it needs API 34+ and a restart with aactl display start --virtual-camera.", false, nil)
	}
	fields := map[string]any{"width": width, "height": height, "dpi": dpi, "focus": focus, "audio": AudioRouteVirtualDevice}
	wantLocked := "pause"
	if allowWhenLocked {
		fields["whenLocked"] = "allow"
		wantLocked = "allow"
	}
	var r Screen
	_, err = c.call(ctx, serial, "display.create", fields, &r)
	if err == nil && (r.DisplayID <= 0 || r.Width != width || r.Height != height || r.DPI != dpi || r.Focus != focus ||
		r.Audio != AudioRouteVirtualDevice || r.WhenLocked != wantLocked) {
		err = protocolError("Invalid virtual audio display result.")
	}
	return r, err
}

// AudioProbe 让 helper 对两条路线各采集 seconds 秒，只返回是否可用、字节数与峰值。
func (c *Client) AudioProbe(ctx context.Context, serial string, id, seconds int) (AudioProbeResult, error) {
	if err := displayID(id); err != nil {
		return AudioProbeResult{}, err
	}
	if seconds < 1 || seconds > maxProbeSeconds {
		return AudioProbeResult{}, apperr.New(apperr.CodeInvalidArgument, "seconds must be 1..3.", false, map[string]any{"field": "seconds"})
	}
	hello, err := c.Hello(ctx, serial)
	if err != nil {
		return AudioProbeResult{}, err
	}
	if !hello.Capabilities["audioStream"] {
		return AudioProbeResult{}, apperr.New(apperr.CodeUnsupportedAPI, "This displayd build cannot capture audio; restart it with a newer helper.", false, nil)
	}
	var r AudioProbeResult
	_, err = c.call(ctx, serial, "display.audioProbe", map[string]any{"displayId": id, "seconds": seconds}, &r)
	if err == nil && (r.DisplayID != id || r.Seconds != seconds || len(r.Routes) != 2) {
		err = protocolError("Invalid audio probe result.")
	}
	return r, err
}

// OpenAudio 开始转发该屏的声音；route 为空时由 helper 选择。旧 helper 返回 UNSUPPORTED_API。
func (c *Client) OpenAudio(ctx context.Context, serial string, id int, route string) (stream *AudioStream, returnErr error) {
	if err := displayID(id); err != nil {
		return nil, err
	}
	if err := ValidAudioRoute(route); err != nil {
		return nil, err
	}
	_, fwd, hello, err := c.connect(ctx, serial)
	if err != nil {
		return nil, err
	}
	defer func() {
		if returnErr != nil {
			returnErr = errorsJoin(returnErr, c.removeForward(ctx, serial, fwd))
		}
	}()
	if !hello.Capabilities["audioStream"] {
		return nil, apperr.New(apperr.CodeUnsupportedAPI, "This displayd build cannot stream audio; restart it with a newer helper.", false, nil)
	}
	conn, err := c.dial(ctx, net.JoinHostPort("127.0.0.1", strconv.Itoa(fwd.LocalPort)))
	if err != nil {
		return nil, apperr.Wrap(apperr.CodeDisplaydNotRunning, "Cannot connect to verified displayd.", true, err)
	}
	header, reader, err := audioStart(ctx, conn, id, route)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	return &AudioStream{Route: header.Route, SampleRate: header.SampleRate, Channels: header.Channels,
		client: c, serial: serial, conn: conn, reader: reader, fwd: fwd, stop: stop}, nil
}

func audioStart(ctx context.Context, conn net.Conn, id int, route string) (audioHeader, *bufio.Reader, error) {
	var header audioHeader
	deadline := time.Now().Add(requestTimeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	if err := conn.SetDeadline(deadline); err != nil {
		return header, nil, err
	}
	request := map[string]any{"id": 1, "method": "display.audio", "displayId": id}
	if route != "" {
		request["route"] = route
	}
	data, _ := json.Marshal(request)
	if _, err := conn.Write(append(data, '\n')); err != nil {
		return header, nil, protocolError("Could not send displayd request.")
	}
	reader := bufio.NewReaderSize(conn, maxMessage+1)
	line, err := reader.ReadSlice('\n')
	if err != nil || len(line) > maxMessage+1 {
		return header, nil, protocolError("Displayd response header is truncated, timed out, or exceeds 16384 bytes.")
	}
	if err := decodeEnvelope(line, &header); err != nil {
		return header, nil, err
	}
	if header.DisplayID != id || header.Codec != "opus" || header.SampleRate != 48000 || header.Channels != 2 ||
		header.Packet != "aad-audio-packet/1" || ValidAudioRoute(header.Route) != nil || header.Route == "" ||
		(route != "" && header.Route != route) {
		return header, nil, protocolError("Invalid displayd audio header.")
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		return header, nil, err
	}
	return header, reader, nil
}

// Next 读取下一个包。helper 结束时返回 *AudioEnded；连接断开时返回 io.EOF 或网络错误。
func (s *AudioStream) Next() (AudioPacket, error) {
	return readAudioPacket(s.reader)
}

func readAudioPacket(reader io.Reader) (AudioPacket, error) {
	var head [13]byte
	if _, err := io.ReadFull(reader, head[:]); err != nil {
		return AudioPacket{}, err
	}
	kind := head[0]
	length := binary.BigEndian.Uint32(head[1:5])
	if length > maxAudioPacket || (kind != AudioPacketConfig && kind != AudioPacketAudio && kind != audioPacketEnd) {
		return AudioPacket{}, protocolError("Invalid displayd audio packet.")
	}
	payload := make([]byte, length)
	if _, err := io.ReadFull(reader, payload); err != nil {
		return AudioPacket{}, err
	}
	if kind == audioPacketEnd {
		return AudioPacket{}, &AudioEnded{Reason: string(payload)}
	}
	return AudioPacket{Type: kind, PTS: binary.BigEndian.Uint64(head[5:13]), Payload: payload}, nil
}

// Close 断开声音流并移除 forward；重复调用是安全的。
func (s *AudioStream) Close() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return nil
	}
	s.closed = true
	s.stop()
	err := s.conn.Close()
	if errors.Is(err, net.ErrClosed) {
		err = nil
	}
	return errorsJoin(err, s.client.removeForward(context.Background(), s.serial, s.fwd))
}
