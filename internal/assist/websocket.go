package assist

// 功能用途：实现回环查看服务需要的 RFC 6455 握手、掩码校验、分片和控制帧。

import (
	"bufio"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	wsText     = 1
	wsBinary   = 2
	wsClose    = 8
	wsPing     = 9
	wsPong     = 10
	maxMessage = 64 * 1024

	// 关闭收尾同时限时、限量，避免客户端靠一直发送或一直不断开占住连接。
	closeDrainTime  = time.Second
	closeDrainBytes = 1024 * 1024
)

type wsConn struct {
	net.Conn
	reader    *bufio.Reader
	writeMu   sync.Mutex
	sentClose bool
}

func headerContains(h http.Header, name, value string) bool {
	for _, line := range h.Values(name) {
		for _, token := range strings.Split(line, ",") {
			if strings.EqualFold(strings.TrimSpace(token), value) {
				return true
			}
		}
	}
	return false
}

func upgrade(w http.ResponseWriter, r *http.Request) (*wsConn, error) {
	key := r.Header.Get("Sec-WebSocket-Key")
	decoded, err := base64.StdEncoding.DecodeString(key)
	if r.ProtoMajor != 1 || r.ProtoMinor < 1 ||
		!headerContains(r.Header, "Connection", "upgrade") ||
		!headerContains(r.Header, "Upgrade", "websocket") ||
		err != nil || len(decoded) != 16 || len(r.Header.Values("Sec-WebSocket-Key")) != 1 {
		w.WriteHeader(http.StatusBadRequest)
		return nil, errors.New("invalid WebSocket handshake")
	}
	if r.Header.Get("Sec-WebSocket-Version") != "13" {
		w.Header().Set("Sec-WebSocket-Version", "13")
		w.WriteHeader(http.StatusUpgradeRequired)
		return nil, errors.New("unsupported WebSocket version")
	}
	conn, buffer, err := http.NewResponseController(w).Hijack()
	if err != nil {
		w.WriteHeader(http.StatusInternalServerError)
		return nil, err
	}
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
	sum := sha1.Sum([]byte(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
	_, err = fmt.Fprintf(buffer, "HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: %s\r\n", base64.StdEncoding.EncodeToString(sum[:]))
	if err == nil {
		err = w.Header().Write(buffer)
	}
	if err == nil {
		_, err = buffer.WriteString("\r\n")
	}
	if err == nil {
		err = buffer.Flush()
	}
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	// 升级握手已结束，清除继承的 HTTP 时限。升级后只由 WS 写帧设置限时，
	// http.Server 的 WriteTimeout 和 IdleTimeout 不会终止静止画面的长连接。
	_ = conn.SetDeadline(time.Time{})
	return &wsConn{Conn: conn, reader: buffer.Reader}, nil
}

type wsError uint16

func (e wsError) Error() string { return fmt.Sprintf("WebSocket close code %d", e) }

func (c *wsConn) readMessage() (byte, []byte, error) {
	var kind byte
	var data []byte
	for {
		final, op, payload, err := c.readFrame(kind, len(data))
		if err != nil {
			return 0, nil, err
		}
		switch op {
		case wsClose:
			if !validClose(payload) {
				return 0, nil, wsError(1002)
			}
			_ = c.writeFrame(wsClose, payload)
			return 0, nil, io.EOF
		case wsPing:
			if err := c.writeFrame(wsPong, payload); err != nil {
				return 0, nil, err
			}
			continue
		case wsPong:
			continue
		case wsText, wsBinary:
			kind = op
		}
		data = append(data, payload...)
		if final {
			if kind == wsText && !utf8.Valid(data) {
				return 0, nil, wsError(1007)
			}
			return kind, data, nil
		}
	}
}

func (c *wsConn) readFrame(kind byte, used int) (bool, byte, []byte, error) {
	var head [8]byte
	if _, err := io.ReadFull(c.reader, head[:2]); err != nil {
		return false, 0, nil, err
	}
	final, op := head[0]&0x80 != 0, head[0]&15
	size := uint64(head[1] & 127)
	control := op >= 8
	if head[0]&0x70 != 0 || head[1]&0x80 == 0 ||
		(control && (!final || size > 125 || op > wsPong)) ||
		(!control && (op > wsBinary || (op == 0) != (kind != 0))) {
		return false, 0, nil, wsError(1002)
	}
	switch size {
	case 126:
		if _, err := io.ReadFull(c.reader, head[:2]); err != nil {
			return false, 0, nil, err
		}
		size = uint64(binary.BigEndian.Uint16(head[:2]))
		if size < 126 {
			return false, 0, nil, wsError(1002)
		}
	case 127:
		if _, err := io.ReadFull(c.reader, head[:]); err != nil {
			return false, 0, nil, err
		}
		size = binary.BigEndian.Uint64(head[:])
		if size < 65536 || size>>63 != 0 {
			return false, 0, nil, wsError(1002)
		}
	}
	if !control && size > uint64(maxMessage-used) {
		return false, 0, nil, wsError(1009)
	}
	if _, err := io.ReadFull(c.reader, head[:4]); err != nil {
		return false, 0, nil, err
	}
	payload := make([]byte, int(size))
	if _, err := io.ReadFull(c.reader, payload); err != nil {
		return false, 0, nil, err
	}
	for i := range payload {
		payload[i] ^= head[i%4]
	}
	return final, op, payload, nil
}

func validClose(data []byte) bool {
	if len(data) == 0 {
		return true
	}
	if len(data) == 1 || !utf8.Valid(data[2:]) {
		return false
	}
	code := binary.BigEndian.Uint16(data)
	return (code >= 1000 && code <= 1014 && code != 1004 && code != 1005 && code != 1006) ||
		(code >= 3000 && code < 5000)
}

func (c *wsConn) writeFrame(op byte, data []byte) error {
	c.writeMu.Lock()
	defer c.writeMu.Unlock()
	if c.sentClose {
		return net.ErrClosed
	}
	c.sentClose = op == wsClose
	_ = c.SetWriteDeadline(time.Now().Add(2 * time.Second))

	var header [10]byte
	header[0] = 0x80 | op
	size := len(data)
	length := 2
	switch {
	case size < 126:
		header[1] = byte(size)
	case size <= 65535:
		header[1] = 126
		binary.BigEndian.PutUint16(header[2:], uint16(size))
		length = 4
	default:
		header[1] = 127
		binary.BigEndian.PutUint64(header[2:], uint64(size))
		length = 10
	}
	buffers := net.Buffers{header[:length]}
	if size != 0 {
		buffers = append(buffers, data)
	}
	_, err := buffers.WriteTo(c.Conn)
	return err
}

// closeWith 发出关闭帧，再有限度地读掉客户端剩余数据，之后由调用方关闭连接。
// 接收缓冲区还有未读数据时关闭 TCP 会发出 RST，Windows 客户端会因此丢掉已收到的关闭帧，
// 看不到关闭原因。时限是整段收尾的绝对期限，客户端零星发送不会让它顺延。
func (c *wsConn) closeWith(code uint16) {
	var data [2]byte
	binary.BigEndian.PutUint16(data[:], code)
	if c.writeFrame(wsClose, data[:]) != nil {
		return
	}
	// 半关闭让客户端立刻看到流结束并主动断开，正常情况下不必等满时限。
	if half, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		_ = half.CloseWrite()
	}
	_ = c.SetReadDeadline(time.Now().Add(closeDrainTime))
	_, _ = io.CopyN(io.Discard, c.reader, closeDrainBytes)
}
