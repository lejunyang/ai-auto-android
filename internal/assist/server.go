package assist

// 功能用途：提供只监听回环的 HTTP/WS 会话，并协调公告、设备探测和退出回收。

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"net/http"
	"os/signal"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

//go:embed viewer.html
var viewerHTML []byte

var bitRatePattern = regexp.MustCompile(`^[1-9][0-9]{0,8}[kKmM]?$\z`)

// Options 定义人工查看会话的启动参数。
type Options struct {
	Serial, Listen, BitRate           string
	ViewOnly, UntilStdinCloses        bool
	MaxViewers, MaxSize, Quality, FPS int
	// Display 为 0 时查看主屏；正整数表示 helper 拥有的虚拟屏。
	Display int
	codecs  []string
	// codecsExplicit 为真时，虚拟屏缺少推流能力会报错而不是静默改用 JPEG。
	codecsExplicit bool
	// Bridge 由 CLI 注入，虚拟屏上的非 ASCII 文字经它插入焦点输入框；为空时只支持 ASCII。
	Bridge TextBridge
	// Audio 只由操作员的 --audio 开启：把该虚拟屏上应用的声音转发给点开声音的查看者。主屏声音从不采集。
	Audio bool
}

// TextBridge 是 assist 在虚拟屏写 Unicode 文字所需的 App Bridge 子集，会话由 `aactl bridge open` 预先建立。
type TextBridge interface {
	Info(ctx context.Context, device string) (json.RawMessage, error)
	InsertText(ctx context.Context, device string, displayID int, text string) (json.RawMessage, error)
}

// bridgeInserts 检查已建立的 Bridge 会话是否声明可用的 text.insert 能力。
func bridgeInserts(ctx context.Context, bridge TextBridge, serial string) error {
	raw, err := bridge.Info(ctx, serial)
	if err != nil {
		return err
	}
	var info struct {
		Capabilities []struct {
			Name      string `json:"name"`
			Available bool   `json:"available"`
		} `json:"capabilities"`
	}
	if json.Unmarshal(raw, &info) != nil {
		return apperr.New(apperr.CodeProtocol, "The bridge returned unreadable device info.", false, nil)
	}
	for _, capability := range info.Capabilities {
		if capability.Name == "text.insert" && capability.Available {
			return nil
		}
	}
	return apperr.New(apperr.CodeUnsupportedAPI, "The Android app does not offer text insertion; update it and enable its accessibility service.", false, nil)
}

// ParseOptions 校验所有参数，包含显式 serial 和回环监听边界。
func ParseOptions(args []string) (Options, error) {
	var o Options
	var codecs string
	flags := flag.NewFlagSet("assist", flag.ContinueOnError)
	flags.SetOutput(io.Discard)
	flags.StringVar(&o.Serial, "device", "", "")
	flags.StringVar(&o.Listen, "listen", "127.0.0.1:0", "")
	flags.BoolVar(&o.ViewOnly, "view-only", false, "")
	flags.BoolVar(&o.UntilStdinCloses, "until-stdin-closes", false, "")
	flags.IntVar(&o.MaxViewers, "max-viewers", 8, "")
	flags.StringVar(&codecs, "codecs", "h264,jpeg", "")
	flags.IntVar(&o.MaxSize, "max-size", 1280, "")
	flags.StringVar(&o.BitRate, "bit-rate", "4M", "")
	flags.IntVar(&o.Quality, "quality", 70, "")
	flags.IntVar(&o.FPS, "fps", 5, "")
	flags.IntVar(&o.Display, "display", 0, "")
	flags.BoolVar(&o.Audio, "audio", false, "")
	if err := flags.Parse(args); err != nil || flags.NArg() > 0 {
		// flag 的原始错误可能含有命令行上的私有值，公开输出只使用固定提示。
		return Options{}, invalid("Invalid assist options.")
	}
	if err := adb.ValidateSerial(o.Serial); err != nil {
		return Options{}, err
	}
	host, port, err := net.SplitHostPort(o.Listen)
	if err != nil {
		return Options{}, invalid("--listen must specify a loopback address and port.")
	}
	if strings.EqualFold(host, "localhost") {
		host = "127.0.0.1"
	}
	if !net.ParseIP(host).IsLoopback() {
		return Options{}, invalid("--listen must use a loopback address.")
	}
	if _, err := strconv.ParseUint(port, 10, 16); err != nil {
		return Options{}, invalid("--listen must specify a numeric port.")
	}
	o.Listen = net.JoinHostPort(host, port)
	for _, codec := range strings.Split(codecs, ",") {
		if (codec != jpegCodec && codec != videoCodec) || slices.Contains(o.codecs, codec) {
			return Options{}, invalid("--codecs must list h264 and/or jpeg without repeats.")
		}
		o.codecs = append(o.codecs, codec)
	}
	if o.Display < 0 {
		return Options{}, invalid("--display must be 0 (primary) or a positive helper-owned virtual display ID.")
	}
	if o.Audio && o.Display == 0 {
		return Options{}, invalid("--audio only works with --display N (N>0); the primary display's sound is never captured.")
	}
	// 虚拟屏能否推 H.264 取决于 helper 能力位，启动时再定；这里只记下用户是否显式要了 H.264。
	flags.Visit(func(f *flag.Flag) { o.codecsExplicit = o.codecsExplicit || f.Name == "codecs" })
	if o.MaxViewers < 1 || o.MaxSize < 2 || o.FPS < 1 || o.FPS > int(time.Second) ||
		o.Quality < 1 || o.Quality > 100 || !bitRatePattern.MatchString(o.BitRate) {
		return Options{}, invalid("Expected positive --max-viewers, --max-size of at least 2, a positive --fps, numeric --bit-rate and --quality in 1..100.")
	}
	return o, nil
}

type helperHello interface {
	Hello(context.Context, string) (vdisplay.Hello, error)
}

// virtualCodecs 在 helper 声明 h264Stream 时保留 H.264；否则显式要求 H.264 报错，默认值则只留 JPEG。
func virtualCodecs(ctx context.Context, helper helperHello, o Options) ([]string, error) {
	if _, err := bitsPerSecond(o.BitRate); err != nil {
		return nil, err
	}
	hello, err := helper.Hello(ctx, o.Serial)
	if err != nil {
		return nil, err
	}
	if hello.Capabilities["h264Stream"] {
		return o.codecs, nil
	}
	if o.codecsExplicit {
		return nil, invalid("This displayd build cannot stream H.264; restart it with a newer helper or use --codecs jpeg.")
	}
	return []string{jpegCodec}, nil
}

func invalid(reason string) error {
	return apperr.New(apperr.CodeInvalidArgument, reason, false, nil)
}

// Serve 核对设备、绑定监听端口并公告会话。返回 announced 供 CLI 区分运行错误和启动信封。
func Serve(parent context.Context, o Options, client *adb.Client, stdin io.Reader, stdout, stderr io.Writer) (announced bool, err error) {
	signalContext, stopSignals := signal.NotifyContext(parent, shutdownSignals()...)
	defer stopSignals()
	ctx, cancel := context.WithCancel(signalContext)
	defer cancel()
	if o.UntilStdinCloses {
		if stdin == nil {
			stdin = strings.NewReader("")
		}
		go func() {
			_, _ = io.Copy(io.Discard, stdin)
			cancel()
		}()
	}
	device, err := client.AssistDevice(signalContext, o.Serial)
	if err != nil {
		return false, err
	}
	client = client.ForAssist(device)
	identity := deviceIdentity{model: device.Model, hardwareSerial: client.AssistHardwareSerial(signalContext, o.Serial)}
	var source screenSource = primarySource{client: client, serial: o.Serial}
	input := client
	if o.Display > 0 {
		// 取帧走 helper，输入带 -d N；两者都绑定同一已核对的 ADB 传输。
		source = virtualSource{displays: vdisplay.New(client), serial: o.Serial, id: o.Display}
		input = client.WithDisplay(o.Display)
		if slices.Contains(o.codecs, videoCodec) {
			codecs, err := virtualCodecs(signalContext, vdisplay.New(client), o)
			if err != nil {
				return false, err
			}
			o.codecs = codecs
		}
	}
	screen, err := source.probe(signalContext)
	if err != nil {
		return false, err
	}
	var audio audioOpener
	if o.Audio {
		if err := requireAudio(signalContext, vdisplay.New(client), o.Serial); err != nil {
			return false, err
		}
		audio = helperAudio{displays: vdisplay.New(client)}
	}
	var live motionSink
	multiTouch := false
	if o.Display > 0 && !o.ViewOnly {
		// 跟手注入需要新版 helper；旧 helper 或握手失败时退回松手合成，不影响取帧。
		motion, err := vdisplay.New(client).OpenMotion(signalContext, o.Serial, o.Display)
		if err != nil {
			_, _ = fmt.Fprintf(stderr, "assist: live touch unavailable, gestures are sent on release: %s\n", apperr.Protocol(err).Message)
		} else {
			live = motion
			multiTouch = motion.MultiTouch
			defer func() {
				cleanup, done := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
				defer done()
				_ = motion.Close(cleanup)
			}()
		}
	}
	var unicode TextBridge
	if o.Display > 0 && !o.ViewOnly && o.Bridge != nil {
		// ASCII 仍走 input -d N；中文等非 ASCII 需要 App 的无障碍服务按屏插入，缺失时只提示不阻止启动。
		if err := bridgeInserts(signalContext, o.Bridge, o.Serial); err != nil {
			_, _ = fmt.Fprintf(stderr, "assist: non-ASCII text unavailable on display %d (run aactl bridge open first): %s\n", o.Display, apperr.Protocol(err).Message)
		} else {
			unicode = o.Bridge
		}
	}
	listener, err := net.Listen("tcp", o.Listen)
	if err != nil {
		return false, apperr.Wrap(apperr.CodeInternal, "Could not listen on the assist address.", false, err)
	}
	defer listener.Close()
	var random [16]byte
	if _, err := rand.Read(random[:]); err != nil {
		return false, err
	}
	token := hex.EncodeToString(random[:])
	addr := listener.Addr().String()
	info := deviceInfo{Serial: o.Serial, Model: device.Model, DisplayID: o.Display, LiveTouch: live != nil, UnicodeText: unicode != nil, MultiTouch: multiTouch, Audio: audio != nil, Width: screen.Width, Height: screen.Height, Rotation: screen.Rotation}
	h := newHub(ctx, o, input, info, screen, stderr)
	h.source = source
	h.motion = live
	h.unicode = unicode
	h.audio = audio
	server := &http.Server{
		Handler: h.handler(token), ReadHeaderTimeout: 3 * time.Second, IdleTimeout: 10 * time.Second,
		WriteTimeout: 5 * time.Second, MaxHeaderBytes: 8 * 1024,
	}
	announcement := message{
		"url": "http://" + addr + "/?token=" + token, "websocket": "ws://" + addr + "/ws?token=" + token,
		"token": token, "source": "android", "view_only": o.ViewOnly, "codecs": o.codecs, "device": info,
	}
	if err := json.NewEncoder(stdout).Encode(announcement); err != nil {
		return false, err
	}
	h.start()
	defer func() {
		cancel()
		_ = server.Close()
		h.shutdown()
	}()
	served := make(chan error, 1)
	go func() { served <- server.Serve(listener) }()
	monitor := make(chan error, 1)
	go func() { monitor <- h.monitorDevice(identity) }()
	select {
	case err := <-served:
		cancel()
		<-monitor
		if !errors.Is(err, http.ErrServerClosed) {
			return true, err
		}
		return true, nil
	case err := <-monitor:
		return true, err
	}
}

func (h *hub) handler(token string) http.Handler {
	digest := sha256.Sum256([]byte(token))
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		if r.URL.Path != "/" && r.URL.Path != "/ws" {
			w.WriteHeader(http.StatusNotFound)
			return
		}
		if r.Method != http.MethodGet {
			w.Header().Set("Allow", http.MethodGet)
			w.WriteHeader(http.StatusMethodNotAllowed)
			return
		}
		provided := sha256.Sum256([]byte(r.URL.Query().Get("token")))
		if subtle.ConstantTimeCompare(provided[:], digest[:]) != 1 {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		if r.URL.Path == "/" {
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			_, _ = w.Write(viewerHTML)
			return
		}
		if !h.reserve() {
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		defer h.unreserve()
		conn, err := upgrade(w, r)
		if err != nil {
			return
		}
		defer conn.Close()
		v := &viewer{conn: conn, wake: make(chan struct{}, 1)}
		if !h.join(v) {
			return
		}
		var writerDone = make(chan struct{})
		go func() {
			defer close(writerDone)
			h.writeViewer(v)
		}()
		var protocolErr wsError
		defer func() {
			h.leave(v)
			if protocolErr == 0 {
				_ = conn.Close()
				<-writerDone
				return
			}
			// 查看者已离开 hub，shutdown 不会再替它关连接，改由会话结束打断下面的等待。
			defer context.AfterFunc(h.ctx, func() { _ = conn.Close() })()
			// 先等发送协程退出：它在关闭帧之后写入会失败并直接关连接，打断收尾。
			<-writerDone
			conn.closeWith(uint16(protocolErr))
		}()
		for {
			op, data, err := conn.readMessage()
			if err != nil {
				_ = errors.As(err, &protocolErr)
				return
			}
			h.receive(v, op, data, time.Now())
		}
	})
}

type deviceIdentity struct {
	model, hardwareSerial string
}

func (id deviceIdentity) matches(current deviceIdentity) bool {
	if id.hardwareSerial != "" && current.hardwareSerial != "" {
		return id.hardwareSerial == current.hardwareSerial
	}
	return id.model == current.model
}

func (h *hub) monitorDevice(identity deviceIdentity) error {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-h.ctx.Done():
			return nil
		case <-ticker.C:
			device, err := h.client.AssistDevice(h.ctx, h.config.Serial)
			if err == nil {
				current := deviceIdentity{model: device.Model, hardwareSerial: h.client.AssistHardwareSerial(h.ctx, h.config.Serial)}
				if !identity.matches(current) {
					err = apperr.New(apperr.CodeDeviceUnreachable, "The ADB device identity changed.", false, nil)
				}
			}
			if h.ctx.Err() != nil {
				return nil
			}
			if err != nil {
				return err
			}
			screen, err := h.source.probe(h.ctx)
			if h.ctx.Err() != nil {
				return nil
			}
			if err != nil {
				h.suspendScreen()
				continue
			}
			h.changeScreen(screen)
		}
	}
}

func (h *hub) log(format string, values ...any) {
	h.logMu.Lock()
	defer h.logMu.Unlock()
	_, _ = fmt.Fprintf(h.stderr, "assist: "+format+"\n", values...)
}
