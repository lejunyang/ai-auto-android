package vdisplay

// 功能用途：打开 displayd 的虚拟屏 H.264 推流连接，按字节流读出 Annex B，并转发关键帧请求。

import (
	"bufio"
	"context"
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

// Stream 是一路正在进行的推流；Read 返回原始 Annex B，Close 断开连接并移除 forward。
type Stream struct {
	Width, Height int

	client *Client
	serial string
	conn   net.Conn
	reader *bufio.Reader
	fwd    adb.Forward
	stop   func() bool

	mu     sync.Mutex
	closed bool
}

type streamHeader struct {
	DisplayID int    `json:"displayId"`
	Width     int    `json:"width"`
	Height    int    `json:"height"`
	Codec     string `json:"codec"`
	Format    string `json:"format"`
}

// OpenStream 校验 helper 与 h264Stream 能力后开始推流；旧 helper 返回 UNSUPPORTED_API，调用方改用 PNG 取帧。
func (c *Client) OpenStream(ctx context.Context, serial string, id, bitRate int) (stream *Stream, returnErr error) {
	if err := displayID(id); err != nil {
		return nil, err
	}
	if bitRate < 500000 || bitRate > 20000000 {
		return nil, apperr.New(apperr.CodeInvalidArgument, "Stream bit rate must be 500000..20000000.", false, nil)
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
	if !hello.Capabilities["h264Stream"] {
		return nil, apperr.New(apperr.CodeUnsupportedAPI, "This displayd build cannot stream H.264; restart it with a newer helper.", false, nil)
	}
	conn, err := c.dial(ctx, net.JoinHostPort("127.0.0.1", strconv.Itoa(fwd.LocalPort)))
	if err != nil {
		return nil, apperr.Wrap(apperr.CodeDisplaydNotRunning, "Cannot connect to verified displayd.", true, err)
	}
	header, reader, err := streamStart(ctx, conn, id, bitRate)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	// 推流没有总期限；调用方取消上下文即断开。
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	return &Stream{Width: header.Width, Height: header.Height, client: c, serial: serial, conn: conn, reader: reader, fwd: fwd, stop: stop}, nil
}

func streamStart(ctx context.Context, conn net.Conn, id, bitRate int) (streamHeader, *bufio.Reader, error) {
	var header streamHeader
	deadline := time.Now().Add(requestTimeout)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	if err := conn.SetDeadline(deadline); err != nil {
		return header, nil, err
	}
	data, _ := json.Marshal(map[string]any{"id": 1, "method": "display.stream", "displayId": id, "bitRate": bitRate})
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
	if header.DisplayID != id || header.Codec != "h264" || header.Format != "annexb" || !dimensions(header.Width, header.Height, 72) || header.Width%2 != 0 || header.Height%2 != 0 {
		return header, nil, protocolError("Invalid displayd stream header.")
	}
	if err := conn.SetDeadline(time.Time{}); err != nil {
		return header, nil, err
	}
	return header, reader, nil
}

// Read 读取 Annex B 字节；连接结束时返回 io.EOF 或网络错误。
func (s *Stream) Read(p []byte) (int, error) { return s.reader.Read(p) }

// RequestKey 请求尽快出关键帧，不重启编码器。
func (s *Stream) RequestKey() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return io.ErrClosedPipe
	}
	_ = s.conn.SetWriteDeadline(time.Now().Add(time.Second))
	_, err := s.conn.Write([]byte{'k'})
	return err
}

// Close 断开推流并移除 forward；重复调用是安全的。
func (s *Stream) Close() error {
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
