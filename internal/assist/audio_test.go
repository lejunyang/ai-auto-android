package assist

// 测试用途：验证声音转发只能配 --display N、没开 --audio 时拒绝 audio 消息、只给点开声音的查看者发 Opus 帧，
// helper 因应用变化结束时自动重连，以及没人听一段时间后断开采集。

import (
	"bytes"
	"context"
	"encoding/binary"
	"io"
	"sync"
	"testing"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/vdisplay"
)

type fakeAudioStream struct {
	packets chan vdisplay.AudioPacket
	end     error
	closed  chan struct{}
	once    sync.Once
}

func (s *fakeAudioStream) Next() (vdisplay.AudioPacket, error) {
	select {
	case packet, ok := <-s.packets:
		if !ok {
			return vdisplay.AudioPacket{}, s.end
		}
		return packet, nil
	case <-s.closed:
		return vdisplay.AudioPacket{}, io.EOF
	}
}

func (s *fakeAudioStream) Close() error {
	s.once.Do(func() { close(s.closed) })
	return nil
}

type fakeAudio struct {
	mu      sync.Mutex
	streams chan *fakeAudioStream
	opens   int
}

func (f *fakeAudio) OpenAudio(context.Context, string, int) (audioStream, string, error) {
	f.mu.Lock()
	f.opens++
	f.mu.Unlock()
	return <-f.streams, vdisplay.AudioRoutePlaybackCapture, nil
}

func newFakeStream() *fakeAudioStream {
	return &fakeAudioStream{packets: make(chan vdisplay.AudioPacket, 4), closed: make(chan struct{})}
}

func TestAudioOptionNeedsVirtualDisplay(t *testing.T) {
	if _, err := ParseOptions([]string{"--device", "TEST", "--audio"}); apperr.Protocol(err).Code != apperr.CodeInvalidArgument {
		t.Fatalf("primary --audio err=%v", err)
	}
	o, err := ParseOptions([]string{"--device", "TEST", "--display", "3", "--audio"})
	if err != nil || !o.Audio {
		t.Fatalf("options=%+v err=%v", o, err)
	}
}

func TestAudioMessageWithoutAudioIsRefused(t *testing.T) {
	h := testHub(t)
	v := testViewer(h)
	send(h, v, `{"type":"audio","on":true}`, time.Now())
	if v.audioOn || !bytes.Contains(lastControl(v), []byte("--audio")) {
		t.Fatalf("audio=%v control=%s", v.audioOn, lastControl(v))
	}
}

func waitFor(t *testing.T, what string, check func() bool) {
	t.Helper()
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) {
		if check() {
			return
		}
		time.Sleep(5 * time.Millisecond)
	}
	t.Fatalf("timed out waiting for %s", what)
}

func queued(h *hub, v *viewer, media string) [][]byte {
	h.mu.Lock()
	defer h.mu.Unlock()
	var out [][]byte
	for _, item := range v.queue {
		if item.media == media {
			out = append(out, item.data)
		}
	}
	return out
}

func TestAudioForwardsOnlyToListenersAndReconnects(t *testing.T) {
	audioIdleClose = 50 * time.Millisecond
	defer func() { audioIdleClose = 30 * time.Second }()
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()
	h := testHub(t, "--display", "3", "--audio")
	h.ctx = ctx
	audio := &fakeAudio{streams: make(chan *fakeAudioStream, 2)}
	h.audio = audio
	listener, other := testViewer(h), testViewer(h)
	done := make(chan struct{})
	go func() { h.runAudio(); close(done) }()

	first := newFakeStream()
	audio.streams <- first
	h.receive(listener, wsText, []byte(`{"type":"audio","on":true}`), time.Now())
	first.packets <- vdisplay.AudioPacket{Type: vdisplay.AudioPacketConfig, Payload: []byte("OpusHead")}
	first.packets <- vdisplay.AudioPacket{Type: vdisplay.AudioPacketAudio, PTS: 20000, Payload: []byte{1, 2}}
	waitFor(t, "two audio frames", func() bool { return len(queued(h, listener, audioMedia)) == 2 })
	frames := queued(h, listener, audioMedia)
	if frames[0][1] != opusCodec || frames[0][2] != 1 || frames[1][2] != 0 || binary.BigEndian.Uint64(frames[1][16:]) != 20 ||
		!bytes.Equal(frames[1][24:], []byte{1, 2}) {
		t.Fatalf("frames = %v", frames)
	}
	if len(queued(h, other, audioMedia)) != 0 {
		t.Fatal("audio reached a viewer that did not turn it on")
	}

	second := newFakeStream()
	audio.streams <- second
	first.end = &vdisplay.AudioEnded{Reason: "appsChanged"}
	close(first.packets)
	waitFor(t, "reconnect", func() bool { audio.mu.Lock(); defer audio.mu.Unlock(); return audio.opens == 2 })

	h.receive(listener, wsText, []byte(`{"type":"audio","on":false}`), time.Now())
	waitFor(t, "idle close", func() bool {
		select {
		case <-second.closed:
			return true
		default:
			return false
		}
	})
	cancel()
	<-done
}
