package vdisplay

// 测试用途：验证声音转发的电脑端：声音屏与探针只在 helper 声明能力时调用并核对结果，声音流校验流头、
// 逐包读出配置与音频包、把结束包报成 AudioEnded，并拒绝超限或未知类型的包。

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"net"
	"strings"
	"testing"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

var audioHello = strings.Replace(streamHello, `"h264Stream":true`, `"h264Stream":true,"audioStream":true,"virtualAudio":true,"playbackCapture":true,"unlockedDisplay":true`, 1)

func audioPacket(kind byte, pts uint64, payload []byte) []byte {
	head := make([]byte, 13)
	head[0] = kind
	binary.BigEndian.PutUint32(head[1:5], uint32(len(payload)))
	binary.BigEndian.PutUint64(head[5:13], pts)
	return append(head, payload...)
}

func audioServer(t *testing.T, hello, header string, body []byte) (*Client, *fakeHost, chan map[string]any) {
	t.Helper()
	c, h := fakeClient(t, nil)
	requests := make(chan map[string]any, 4)
	c.dial = func(context.Context, string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			reader := bufio.NewReader(b)
			line, _ := reader.ReadBytes('\n')
			var req map[string]any
			_ = json.Unmarshal(line, &req)
			requests <- req
			if req["method"] == "hello" {
				_, _ = b.Write([]byte(hello))
				return
			}
			_, _ = b.Write([]byte(header))
			_, _ = b.Write(body)
			_, _ = reader.ReadByte()
		}()
		return a, nil
	}
	return c, h, requests
}

const okAudioHeader = `{"id":1,"ok":true,"result":{"displayId":7,"codec":"opus","sampleRate":48000,"channels":2,"route":"playbackCapture","packet":"aad-audio-packet/1"}}` + "\n"

func TestAudioStreamReadsPacketsAndReportsEnd(t *testing.T) {
	var body bytes.Buffer
	body.Write(audioPacket(AudioPacketConfig, 0, []byte("OpusHead")))
	body.Write(audioPacket(AudioPacketAudio, 20000, []byte{1, 2, 3}))
	body.Write(audioPacket(audioPacketEnd, 0, []byte("appsChanged")))
	c, h, requests := audioServer(t, audioHello, okAudioHeader, body.Bytes())
	s, err := c.OpenAudio(context.Background(), "SERIAL", 7, "")
	if err != nil {
		t.Fatal(err)
	}
	<-requests
	if req := <-requests; req["method"] != "display.audio" || req["displayId"] != float64(7) || len(req) != 3 {
		t.Fatalf("request = %v", req)
	}
	if s.Route != AudioRoutePlaybackCapture || s.SampleRate != 48000 || s.Channels != 2 {
		t.Fatalf("stream = %+v", s)
	}
	config, err := s.Next()
	if err != nil || config.Type != AudioPacketConfig || string(config.Payload) != "OpusHead" {
		t.Fatalf("config = %+v %v", config, err)
	}
	audio, err := s.Next()
	if err != nil || audio.Type != AudioPacketAudio || audio.PTS != 20000 || len(audio.Payload) != 3 {
		t.Fatalf("audio = %+v %v", audio, err)
	}
	_, err = s.Next()
	var ended *AudioEnded
	if !errors.As(err, &ended) || ended.Reason != "appsChanged" {
		t.Fatalf("end = %v", err)
	}
	if err := s.Close(); err != nil || h.removed != 1 {
		t.Fatal("close", err, h)
	}
	if s.Close() != nil || h.removed != 1 {
		t.Fatal("close must be idempotent")
	}
}

func TestAudioStreamRejectsOldHelpersBadHeadersAndPackets(t *testing.T) {
	for _, tc := range []struct {
		hello, header, route, code string
	}{
		{streamHello, okAudioHeader, "", apperr.CodeUnsupportedAPI},
		{audioHello, strings.Replace(okAudioHeader, `"codec":"opus"`, `"codec":"aac"`, 1), "", apperr.CodeProtocol},
		{audioHello, strings.Replace(okAudioHeader, `"displayId":7`, `"displayId":8`, 1), "", apperr.CodeProtocol},
		{audioHello, okAudioHeader, AudioRouteVirtualDevice, apperr.CodeProtocol},
		{audioHello, `{"id":1,"ok":false,"error":{"code":"AUDIO_UNAVAILABLE","message":"no policy"}}` + "\n", "", "AUDIO_UNAVAILABLE"},
		{audioHello, okAudioHeader, "submix", apperr.CodeInvalidArgument},
	} {
		c, h, _ := audioServer(t, tc.hello, tc.header, nil)
		_, err := c.OpenAudio(context.Background(), "SERIAL", 7, tc.route)
		requireCode(t, err, tc.code)
		if tc.code != apperr.CodeInvalidArgument && h.removed != 1 {
			t.Fatalf("%s: forward not removed", tc.code)
		}
	}
	for _, packet := range [][]byte{audioPacket(9, 0, nil), append(audioPacket(AudioPacketAudio, 0, nil)[:1], 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)} {
		if _, err := readAudioPacket(bytes.NewReader(packet)); err == nil {
			t.Fatalf("accepted packet %v", packet)
		}
	}
}

func TestVirtualAudioCreateAndProbeCheckCapabilitiesAndResults(t *testing.T) {
	created := `{"displayId":7,"width":720,"height":1280,"dpi":240,"focus":"isolated","focusIsolated":true,"whenLocked":"pause","audio":"virtualDevice"}`
	c, requests := unlockedClient(t, audioHello, created)
	screen, err := c.CreateVirtualAudio(context.Background(), "SERIAL", 720, 1280, 240, "", false)
	if err != nil || screen.Audio != AudioRouteVirtualDevice {
		t.Fatalf("screen=%+v err=%v", screen, err)
	}
	if req := (*requests)[len(*requests)-1]; req["audio"] != "virtualDevice" || req["whenLocked"] != nil {
		t.Fatalf("request = %v", req)
	}
	old, _ := unlockedClient(t, streamHello, created)
	_, err = old.CreateVirtualAudio(context.Background(), "SERIAL", 720, 1280, 240, "", false)
	requireCode(t, err, apperr.CodeUnsupportedAPI)
	locked, _ := unlockedClient(t, audioHello, created)
	_, err = locked.CreateVirtualAudio(context.Background(), "SERIAL", 720, 1280, 240, "", true)
	requireCode(t, err, apperr.CodeProtocol)

	probe := `{"displayId":7,"seconds":2,"routes":[{"route":"virtualDevice","available":false,"peak":0,"code":"UNSUPPORTED_API","message":"no"},{"route":"playbackCapture","available":true,"bytes":384000,"peak":12000,"apps":1}]}`
	p, probeRequests := unlockedClient(t, audioHello, probe)
	p.dial = probeDial(audioHello, probe, probeRequests)
	result, err := p.AudioProbe(context.Background(), "SERIAL", 7, 2)
	if err != nil || len(result.Routes) != 2 || !result.Routes[1].Available || result.Routes[1].Peak != 12000 {
		t.Fatalf("probe=%+v err=%v", result, err)
	}
	if _, err := p.AudioProbe(context.Background(), "SERIAL", 7, 4); apperr.Protocol(err).Code != apperr.CodeInvalidArgument {
		t.Fatalf("seconds=4 err=%v", err)
	}
}

func probeDial(hello, result string, requests *[]map[string]any) func(context.Context, string) (net.Conn, error) {
	return func(context.Context, string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() {
			defer b.Close()
			line, _ := bufio.NewReader(b).ReadBytes('\n')
			var req map[string]any
			_ = json.Unmarshal(line, &req)
			*requests = append(*requests, req)
			reply := hello
			if req["method"] == "display.audioProbe" {
				reply = `{"id":1,"ok":true,"result":` + result + `}` + "\n"
			}
			_, _ = b.Write([]byte(reply))
		}()
		return a, nil
	}
}
