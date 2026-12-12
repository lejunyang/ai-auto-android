package assist

// 测试用途：从 TCP 端验证 RFC 6455 握手、分片、控制帧、帧长和掩码约束。

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
)

func connectWS(t *testing.T, address string) (net.Conn, *bufio.Reader, *http.Response) {
	t.Helper()
	u, err := url.Parse(address)
	if err != nil {
		t.Fatal(err)
	}
	conn, err := net.DialTimeout("tcp", u.Host, 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))
	_, err = fmt.Fprintf(conn, "GET %s HTTP/1.1\r\nHost: %s\r\nConnection: keep-alive, Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n", u.RequestURI(), u.Host)
	if err != nil {
		t.Fatal(err)
	}
	reader := bufio.NewReader(conn)
	response, err := http.ReadResponse(reader, nil)
	if err != nil {
		t.Fatal(err)
	}
	return conn, reader, response
}

func serverFrame(t *testing.T, reader io.Reader) (byte, []byte) {
	t.Helper()
	var head [8]byte
	if _, err := io.ReadFull(reader, head[:2]); err != nil {
		t.Fatal(err)
	}
	if head[0]&0xf0 != 0x80 || head[1]&0x80 != 0 {
		t.Fatalf("server frame flags %x", head[:2])
	}
	op, size := head[0]&15, int(head[1])
	if size == 126 {
		if _, err := io.ReadFull(reader, head[:2]); err != nil {
			t.Fatal(err)
		}
		size = int(binary.BigEndian.Uint16(head[:2]))
	} else if size == 127 {
		if _, err := io.ReadFull(reader, head[:]); err != nil {
			t.Fatal(err)
		}
		size = int(binary.BigEndian.Uint64(head[:]))
	}
	data := make([]byte, size)
	if _, err := io.ReadFull(reader, data); err != nil {
		t.Fatal(err)
	}
	return op, data
}

func maskedFrame(first byte, payload []byte) []byte {
	data := []byte{first, 0x80}
	size := len(payload)
	if size < 126 {
		data[1] |= byte(size)
	} else if size < 65536 {
		data[1] |= 126
		data = binary.BigEndian.AppendUint16(data, uint16(size))
	} else {
		data[1] |= 127
		data = binary.BigEndian.AppendUint64(data, uint64(size))
	}
	mask := []byte{12, 34, 56, 78}
	data = append(data, mask...)
	for i, value := range payload {
		data = append(data, value^mask[i%len(mask)])
	}
	return data
}

func testHTTP(t *testing.T) *httptest.Server {
	t.Helper()
	options, _ := ParseOptions([]string{"--device", "TEST", "--max-viewers", "1"})
	h := newHub(context.Background(), options, nil, deviceInfo{Serial: "TEST"}, adb.PrimaryDisplay{Width: 10, Height: 20}, io.Discard)
	server := httptest.NewServer(h.handler("abc123"))
	t.Cleanup(server.Close)
	return server
}

func TestHTTPAuthenticationAndHeaders(t *testing.T) {
	server := testHTTP(t)
	for _, tc := range []struct {
		method, path string
		status       int
	}{
		{"GET", "/", 401}, {"GET", "/ws", 401}, {"GET", "/?token=wrong", 401},
		{"GET", "/ws?token=wrong", 401}, {"POST", "/?token=abc123", 405}, {"GET", "/other?token=abc123", 404},
		{"GET", "/?token=abc123&lang=en", 200},
	} {
		req, err := http.NewRequest(tc.method, server.URL+tc.path, nil)
		if err != nil {
			t.Fatal(err)
		}
		res, err := server.Client().Do(req)
		if err != nil {
			t.Fatal(err)
		}
		body, _ := io.ReadAll(res.Body)
		_ = res.Body.Close()
		if res.StatusCode != tc.status || (tc.status != 200 && len(body) != 0) ||
			res.Header.Get("Cache-Control") != "no-store" || res.Header.Get("Referrer-Policy") != "no-referrer" ||
			res.Header.Get("X-Content-Type-Options") != "nosniff" {
			t.Fatalf("%s %s: %d %v", tc.method, tc.path, res.StatusCode, res.Header)
		}
	}
}

func TestWebSocketHandshakeFragmentPingAndClose(t *testing.T) {
	server := testHTTP(t)
	conn, r, res := connectWS(t, server.URL+"/ws?token=abc123")
	if res.StatusCode != 101 || res.Header.Get("Sec-WebSocket-Accept") != "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=" ||
		res.Header.Get("Cache-Control") != "no-store" {
		t.Fatalf("upgrade response: %v", res)
	}
	for _, kind := range []string{"ready", "control"} {
		op, data := serverFrame(t, r)
		if op != wsText || !bytes.Contains(data, []byte(`"type":"`+kind+`"`)) {
			t.Fatalf("frame %d %s", op, data)
		}
	}
	_, _, blocked := connectWS(t, server.URL+"/ws?token=abc123")
	if blocked.StatusCode != 503 {
		t.Fatalf("connection limit: %v", blocked.Status)
	}

	_, err := conn.Write(bytes.Join([][]byte{
		maskedFrame(wsText, []byte(`{"type":"hel`)),
		maskedFrame(0x80|wsPing, []byte("ping")),
		maskedFrame(0x80, []byte(`lo","accept":["jpeg"]}`)),
	}, nil))
	if err != nil {
		t.Fatal(err)
	}
	if op, payload := serverFrame(t, r); op != wsPong || string(payload) != "ping" {
		t.Fatalf("pong %d %q", op, payload)
	}
	op, payload := serverFrame(t, r)
	var mode struct {
		Type string
		Mode struct{ Codec string }
	}
	if err := json.Unmarshal(payload, &mode); op != wsText || err != nil || mode.Type != "mode" || mode.Mode.Codec != "jpeg" {
		t.Fatalf("mode %d %s", op, payload)
	}
	_, _ = conn.Write(maskedFrame(0x80|wsClose, []byte{3, 232}))
	if op, payload := serverFrame(t, r); op != wsClose || binary.BigEndian.Uint16(payload) != 1000 {
		t.Fatalf("close %d %x", op, payload)
	}
}

func TestWebSocketRejectsBadClientFrames(t *testing.T) {
	for _, tc := range []struct {
		name   string
		frames [][]byte
		code   uint16
	}{
		{"unmasked", [][]byte{{0x81, 1, 'x'}}, 1002},
		{"fragmented ping", [][]byte{maskedFrame(wsPing, []byte("x"))}, 1002},
		{"bad utf8", [][]byte{maskedFrame(0x81, []byte{0xff})}, 1007},
		{"too large", [][]byte{maskedFrame(0x81, make([]byte, maxMessage+1))}, 1009},
		{"fragmented too large", [][]byte{maskedFrame(wsText, make([]byte, maxMessage)), maskedFrame(0x80, []byte("x"))}, 1009},
	} {
		t.Run(tc.name, func(t *testing.T) {
			server := testHTTP(t)
			conn, r, res := connectWS(t, server.URL+"/ws?token=abc123")
			if res.StatusCode != 101 {
				t.Fatal(res.Status)
			}
			serverFrame(t, r)
			serverFrame(t, r)
			for _, frame := range tc.frames {
				_, _ = conn.Write(frame)
			}
			op, payload := serverFrame(t, r)
			if op != wsClose || len(payload) != 2 || binary.BigEndian.Uint16(payload) != tc.code {
				t.Fatalf("close %d %x", op, payload)
			}
		})
	}
}

func TestServerBinaryLengths(t *testing.T) {
	for _, size := range []int{0, 125, 126, 65535, 65536} {
		left, right := net.Pipe()
		_ = right.SetDeadline(time.Now().Add(time.Second))
		data := []byte(strings.Repeat("x", size))
		sent := make(chan error, 1)
		go func() { sent <- (&wsConn{Conn: left}).writeFrame(wsBinary, data) }()
		op, got := serverFrame(t, right)
		if op != wsBinary || !bytes.Equal(got, data) {
			t.Fatalf("size %d -> %d", size, len(got))
		}
		if err := <-sent; err != nil {
			t.Fatal(err)
		}
		_ = left.Close()
		_ = right.Close()
	}
}
