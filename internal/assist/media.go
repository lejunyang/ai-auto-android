package assist

// 功能用途：按观看需求启停截图和录像，处理分辨率变化、编码器退化和关键帧刷新。

import (
	"context"
	"errors"
	"fmt"
	"math"
	"slices"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
)

func waitUntil(ctx context.Context, wake <-chan struct{}) bool {
	select {
	case <-ctx.Done():
		return false
	case <-wake:
		return ctx.Err() == nil
	}
}

func delay(ctx context.Context, duration time.Duration) bool {
	timer := time.NewTimer(duration)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return ctx.Err() == nil
	}
}

func scaledSize(w, h, limit int) (int, int) {
	scale := math.Min(1, float64(limit)/float64(max(w, h)))
	return max(1, int(math.Round(float64(w)*scale))), max(1, int(math.Round(float64(h)*scale)))
}

func (h *hub) runJPEG() {
	for waitUntil(h.ctx, h.jpegWake) {
		h.mu.Lock()
		if !h.hasMode(jpegCodec) {
			h.mu.Unlock()
			continue
		}
		ctx, cancel := context.WithCancel(h.ctx)
		h.jpegCancel = cancel
		screen := h.screen
		h.mu.Unlock()

		h.captureJPEG(ctx, screen)
		cancel()
		h.mu.Lock()
		h.jpegCancel = nil
		h.mu.Unlock()
	}
}

func (h *hub) captureJPEG(ctx context.Context, screen adb.PrimaryDisplay) {
	started := time.Now()
	period := time.Second / time.Duration(h.config.FPS)
	var warned bool
	for ctx.Err() == nil {
		before := time.Now()
		shot, err := h.source.capturePNG(ctx, screen)
		if err == nil && ctx.Err() == nil {
			if !h.sameJPEG(shot.SHA256) {
				w, hgt, data, err := makeJPEG(shot.Bytes, h.config.MaxSize, h.config.Quality)
				if err == nil {
					h.publishJPEG(ctx, shot.SHA256, encodeFrame(1, true, w, hgt, time.Since(started), data))
				} else if !warned {
					h.reportJPEGError()
				}
				warned = err != nil
			}
		} else if ctx.Err() == nil && !warned {
			h.reportJPEGError()
			warned = true
		}
		if !delay(ctx, time.Until(before.Add(period))) {
			return
		}
	}
}

func (h *hub) sameJPEG(hash string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.lastJPEGHash == hash
}

func (h *hub) publishJPEG(ctx context.Context, hash string, frame []byte) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if ctx.Err() != nil {
		return
	}
	h.lastJPEG, h.lastJPEGHash = frame, hash
	for v := range h.viewers {
		if v.mode == jpegCodec {
			v.jpeg(frame)
		}
	}
}

func (h *hub) reportJPEGError() {
	h.log("could not capture JPEG from the %s", h.source.name())
	h.mu.Lock()
	defer h.mu.Unlock()
	for v := range h.viewers {
		if v.mode == jpegCodec {
			v.fail("Could not capture the " + h.source.name() + ".")
		}
	}
}

func (h *hub) runVideo() {
	var lastStart time.Time
	var cleanup videoStream
	defer func() { h.retryVideoCleanup(cleanup) }()
	for waitUntil(h.ctx, h.videoWake) {
		h.mu.Lock()
		if !h.hasMode(videoCodec) {
			h.mu.Unlock()
			continue
		}
		ctx, cancel := context.WithCancel(h.ctx)
		h.videoCancel = cancel
		screen := h.screen
		h.mu.Unlock()

		err := h.captureVideo(ctx, screen, &lastStart, &cleanup)
		h.mu.Lock()
		if err != nil && ctx.Err() == nil {
			h.disableVideo()
		}
		cancel()
		h.stream, h.videoCancel = nil, nil
		h.mu.Unlock()
		if err != nil {
			h.log("H.264 pipeline: %v", err)
		}
	}
}

const (
	videoRestartInterval = time.Second
	// 损坏流优先恢复。所有重启仍至少相隔 500 ms，每秒最多启动两段。
	videoRecoveryInterval = 500 * time.Millisecond
)

var errKeyframeRequested = errors.New("h264 keyframe requested")

func (h *hub) captureVideo(ctx context.Context, screen adb.PrimaryDisplay, lastStart *time.Time, cleanup *videoStream) error {
	w, height := scaledSize(screen.Width, screen.Height, h.config.MaxSize)
	w, height = max(2, w/2*2), max(2, height/2*2)
	aligned := false
	interval := videoRestartInterval
	for ctx.Err() == nil {
		if !delay(ctx, time.Until(lastStart.Add(interval))) {
			break
		}
		h.resetVideoStream()
		if *cleanup != nil {
			h.retryVideoCleanup(*cleanup)
			*cleanup = nil
		}
		if ctx.Err() != nil {
			break
		}
		*lastStart = time.Now()
		delivered, streamErr, retry := h.videoSegment(ctx, screen, w, height, *lastStart)
		*cleanup = retry
		if ctx.Err() != nil {
			break
		}
		interval = videoRestartInterval
		if errors.Is(streamErr, errIdleSplit) {
			interval = videoRecoveryInterval
			continue
		}
		if errors.Is(streamErr, errKeyframeRequested) || delivered {
			continue
		}
		nextW, nextH := w/16*16, height/16*16
		if aligned || nextW < 16 || nextH < 16 {
			return fmt.Errorf("screenrecord did not provide a keyframe; switching to JPEG")
		}
		aligned = true
		w, height = nextW, nextH
	}
	return nil
}

func (h *hub) resetVideoStream() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.stream = nil
	for v := range h.viewers {
		if v.mode == videoCodec {
			v.dropMedia(videoCodec)
			v.awaitKey, v.needStream = true, true
		}
	}
	select {
	case <-h.keyRequest:
	default:
	}
}

func (h *hub) retryVideoCleanup(recording videoStream) {
	if recording != nil {
		if err := recording.Close(); err != nil {
			h.log("h264 recording cleanup retry failed: %v", err)
		}
	}
}

func (h *hub) videoSegment(ctx context.Context, screen adb.PrimaryDisplay, w, height int, started time.Time) (delivered bool, streamErr error, retry videoStream) {
	attempt, cancel := context.WithCancel(ctx)
	defer cancel()
	recording, err := h.source.startVideo(attempt, screen, w, height, h.config.BitRate)
	if err != nil {
		return false, err, nil
	}
	// helper 推流按虚拟屏自身尺寸编码，帧头和 stream 消息用实际尺寸。
	if sized, ok := recording.(interface{ size() (int, int) }); ok {
		w, height = sized.size()
	}
	keyer, canRequestKey := recording.(interface{ requestKey() error })
	units := make(chan accessUnit, 2)
	done := make(chan struct{})
	var readErr error
	go func() {
		defer close(done)
		defer close(units)
		readErr = readAnnexB(attempt, recording, func(unit accessUnit) {
			select {
			case units <- unit:
			case <-attempt.Done():
			}
		})
	}()
	defer func() {
		cancel()
		if err := recording.Close(); err != nil {
			h.log("h264 recording cleanup failed: %v", err)
			retry = recording
		}
		<-done
	}()

	deadline := time.NewTimer(4 * time.Second)
	defer deadline.Stop()
	var restart *time.Timer
	var restartTime <-chan time.Time
	defer func() {
		if restart != nil {
			restart.Stop()
		}
	}()
	for {
		select {
		case <-ctx.Done():
			return delivered, ctx.Err(), nil
		case <-deadline.C:
			return delivered, nil, nil
		case <-restartTime:
			return delivered, errKeyframeRequested, nil
		case <-h.keyRequest:
			if canRequestKey {
				// helper 编码器可按需出关键帧，不必重启整段推流。
				if err := keyer.requestKey(); err != nil {
					return delivered, err, nil
				}
				continue
			}
			if restart == nil {
				restart = time.NewTimer(time.Until(started.Add(videoRestartInterval)))
				restartTime = restart.C
			}
		case unit, ok := <-units:
			if !ok {
				if errors.Is(readErr, errIdleSplit) {
					h.resetVideoStream()
					h.log("h264 access unit split by idle flush; restarting stream")
				}
				return delivered, readErr, nil
			}
			if !delivered {
				if !unit.key {
					continue
				}
				deadline.Reset(time.Until(started.Add(h.source.segmentLimit())))
				delivered = true
			}
			h.publishVideo(ctx, unit, w, height, time.Since(started))
		}
	}
}

func (h *hub) publishVideo(ctx context.Context, unit accessUnit, w, height int, elapsed time.Duration) {
	frame := encodeFrame(3, unit.key, w, height, elapsed, unit.data)
	h.mu.Lock()
	defer h.mu.Unlock()
	if ctx.Err() != nil {
		return
	}
	if h.stream == nil && unit.key {
		h.stream = message{"type": "stream", "codec": videoCodec, "webcodecs": unit.webcodecs, "width": w, "height": height}
	}
	for v := range h.viewers {
		if v.mode == videoCodec {
			v.video(frame, unit.key, h.stream)
		}
	}
}

func (h *hub) disableVideo() {
	h.codecs = slices.DeleteFunc(h.codecs, func(codec string) bool { return codec == videoCodec })
	if !slices.Contains(h.codecs, jpegCodec) {
		h.codecs = append(h.codecs, jpegCodec)
	}
	for v := range h.viewers {
		if v.mode == videoCodec {
			v.dropMedia(videoCodec)
			v.mode = jpegCodec
			v.control(message{"type": "mode", "mode": message{"codec": jpegCodec}})
			v.jpeg(h.lastJPEG)
		}
	}
	h.updatePipelines()
}
