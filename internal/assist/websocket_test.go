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
	"testing/synctest"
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
	_, server := testHTTPHub(t, context.Background())
	return server
}

func testHTTPHub(t *testing.T, ctx context.Context) (*hub, *httptest.Server) {
	t.Helper()
	options, _ := ParseOptions([]string{"--device", "TEST", "--max-viewers", "1"})
	h := newHub(ctx, options, nil, deviceInfo{Serial: "TEST"}, adb.PrimaryDisplay{Width: 10, Height: 20}, io.Discard)
	server := httptest.NewServer(h.handler("abc123"))
	t.Cleanup(server.Close)
	return h, server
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

// 回归：服务端带着未读数据关闭会发 RST，Windows 客户端随之丢掉关闭帧。
// 客户端故意晚读，让服务端有足够时间先关闭，不依赖竞态碰运气复现。
func TestWebSocketCloseFrameSurvivesUnreadData(t *testing.T) {
	server := testHTTP(t)
	conn, r, _ := connectWS(t, server.URL+"/ws?token=abc123")
	serverFrame(t, r)
	serverFrame(t, r)
	if _, err := conn.Write(maskedFrame(0x81, make([]byte, 4*maxMessage))); err != nil {
		t.Fatal(err)
	}
	time.Sleep(100 * time.Millisecond)
	if op, payload := serverFrame(t, r); op != wsClose || binary.BigEndian.Uint16(payload) != 1009 {
		t.Fatalf("close %d %x", op, payload)
	}
	if _, err := r.ReadByte(); err != io.EOF {
		t.Fatalf("after close frame: %v", err)
	}
}

// 恶意客户端既不断开也不停发时，收尾必须受绝对时限和字节上限约束。
func TestWebSocketCloseDrainIsBounded(t *testing.T) {
	for _, tc := range []struct {
		name  string
		chunk int
		pause time.Duration
		took  time.Duration
	}{
		{"silent", 0, 0, closeDrainTime},
		{"trickle", 1, closeDrainTime / 10, closeDrainTime},
		{"flood", 32 * 1024, 0, 0},
	} {
		t.Run(tc.name, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				left, right := net.Pipe()
				defer right.Close()
				sent := make(chan int, 1)
				go func() {
					total := 0
					defer func() { sent <- total }()
					serverFrame(t, right)
					for tc.chunk > 0 {
						n, err := right.Write(make([]byte, tc.chunk))
						total += n
						if err != nil {
							return
						}
						time.Sleep(tc.pause)
					}
				}()
				c := &wsConn{Conn: left, reader: bufio.NewReader(left)}
				start := time.Now()
				c.closeWith(1009)
				if took := time.Since(start); took != tc.took {
					t.Fatalf("drain took %v, want %v", took, tc.took)
				}
				_ = left.Close()
				if total := <-sent; total > closeDrainBytes+c.reader.Size() {
					t.Fatalf("drained %d bytes", total)
				}
			})
		})
	}
}

// 收尾期间查看者已失去控制权，会话结束时也不必等满收尾时限。
func TestWebSocketCloseDrainReleasesViewerAndStopsWithSession(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	h, server := testHTTPHub(t, ctx)
	conn, r, _ := connectWS(t, server.URL+"/ws?token=abc123")
	serverFrame(t, r)
	serverFrame(t, r)
	if _, err := conn.Write([]byte{0x81, 1, 'x'}); err != nil {
		t.Fatal(err)
	}
	if op, _ := serverFrame(t, r); op != wsClose {
		t.Fatalf("close %d", op)
	}
	h.mu.Lock()
	viewers, holder, reserved := len(h.viewers), h.holder, h.reserved
	h.mu.Unlock()
	if viewers != 0 || holder != nil || reserved != 1 {
		t.Fatalf("draining viewer still active: %d %v %d", viewers, holder, reserved)
	}
	start := time.Now()
	cancel()
	h.shutdown()
	if took := time.Since(start); took > closeDrainTime/2 {
		t.Fatalf("shutdown waited %v for the drain", took)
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
