package assist

// 功能用途：把 screenrecord 的 Annex B 输出拼成访问单元，并在静止间隙送出最后一帧。

import (
	"bytes"
	"context"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"time"
)

const (
	// 较长的间隔容纳网络 ADB 在同一帧内的分段传输。正常帧按起始码切分，
	// 只有静止前的末帧和间隔较长的低帧率画面需要等到这个时限。
	frameIdle     = 100 * time.Millisecond
	maxAccessUnit = 8 * 1024 * 1024
)

var errIdleSplit = errors.New("h264 access unit split by idle flush")

type accessUnit struct {
	data      []byte
	key       bool
	webcodecs string
}

type annexB struct {
	pending   []byte
	sps, pps  []byte
	slices    []byte
	key       bool
	afterIdle bool
	emit      func(accessUnit)
}

func startCode(data []byte) (position, length int) {
	index := bytes.Index(data, []byte{0, 0, 1})
	if index > 0 && data[index-1] == 0 {
		return index - 1, 4
	}
	return index, 3
}

func (a *annexB) push(data []byte) error {
	if len(a.pending)+len(data) > maxAccessUnit {
		return fmt.Errorf("screenrecord NAL exceeds the frame limit")
	}
	a.pending = append(a.pending, data...)
	if a.afterIdle {
		// 起始码自身也可能跨两次读取。零字节还不能判定是 NAL 的续段。
		suffix := bytes.TrimLeft(a.pending, "\x00")
		if len(suffix) == 0 {
			return nil
		}
		if suffix[0] != 1 || len(a.pending)-len(suffix) < 2 {
			return errIdleSplit
		}
		a.afterIdle = false
	}
	index, prefix := startCode(a.pending)
	if index < 0 {
		return nil
	}
	a.pending = a.pending[index:]
	for {
		next, nextPrefix := startCode(a.pending[prefix:])
		if next < 0 {
			// 看到下一段切片的头即可确认前一帧边界，不必再等下一段完整到达。
			if len(a.pending) >= prefix+2 {
				kind := a.pending[prefix] & 31
				if newPicture(kind, a.pending[prefix+1], a.key) || separatesPictures(kind) {
					a.frame()
				}
			}
			return nil
		}
		end := prefix + next
		if err := a.nal(a.pending[prefix:end]); err != nil {
			return err
		}
		a.pending = a.pending[end:]
		prefix = nextPrefix
	}
}

func (a *annexB) flush(idle bool) error {
	index, prefix := startCode(a.pending)
	// 空闲时保留不完整的起始码或 NAL 头，等下一次读取再判断。
	if idle && (index < 0 || len(a.pending) < index+prefix+2) {
		return nil
	}
	var boundary []byte
	if index >= 0 {
		payload := a.pending[index+prefix:]
		if idle {
			// 末尾的零也可能是下一条起始码的一部分，保留到下次读取再确认。
			zeros := len(payload) - len(bytes.TrimRight(payload, "\x00"))
			boundary = make([]byte, min(zeros, 3))
		}
		if err := a.nal(payload); err != nil {
			return err
		}
	}
	a.pending = boundary
	a.frame()
	a.afterIdle = idle
	return nil
}

func appendNAL(dst, nal []byte) []byte {
	dst = append(dst, 0, 0, 0, 1)
	return append(dst, nal...)
}

func (a *annexB) nal(nal []byte) error {
	nal = bytes.TrimRight(nal, "\x00")
	if len(nal) < 2 {
		return nil
	}
	kind := nal[0] & 31
	switch kind {
	case 7, 8:
		a.frame()
		if kind == 7 && len(nal) >= 4 {
			a.sps = appendNAL(a.sps[:0], nal)
		} else if kind == 8 {
			a.pps = appendNAL(a.pps[:0], nal)
		}
	case 1, 5:
		// first_mb_in_slice 是第一个 Exp-Golomb 字段，首位为 1 表示值为 0。
		// Android 编码器按宏块顺序输出切片，同一画面的后续切片保留在当前访问单元。
		if newPicture(kind, nal[1], a.key) {
			a.frame()
		}
		if len(a.slices)+len(nal)+4 > maxAccessUnit {
			return fmt.Errorf("screenrecord access unit exceeds the frame limit")
		}
		a.key = kind == 5
		a.slices = appendNAL(a.slices, nal)
	case 6, 9, 10, 11, 14, 15, 16, 17, 18:
		a.frame()
	}
	return nil
}

func newPicture(kind, sliceHeader byte, previousKey bool) bool {
	return (kind == 1 || kind == 5) && (sliceHeader&0x80 != 0 || (kind == 5) != previousKey)
}

func separatesPictures(kind byte) bool {
	switch kind {
	case 6, 7, 8, 9, 10, 11, 14, 15, 16, 17, 18:
		return true
	default:
		return false
	}
}

func (a *annexB) frame() {
	if len(a.slices) == 0 {
		return
	}
	if !a.key {
		a.emit(accessUnit{data: a.slices})
	} else if len(a.sps) >= 8 && len(a.pps) > 0 {
		data := make([]byte, 0, len(a.sps)+len(a.pps)+len(a.slices))
		data = append(data, a.sps...)
		data = append(data, a.pps...)
		data = append(data, a.slices...)
		a.emit(accessUnit{data: data, key: true, webcodecs: "avc1." + hex.EncodeToString(a.sps[5:8])})
	}
	a.slices, a.key = nil, false
}

func readAnnexB(ctx context.Context, source io.Reader, emit func(accessUnit)) error {
	type chunk struct {
		data []byte
		err  error
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	chunks := make(chan chunk)
	go func() {
		for {
			buf := make([]byte, 32*1024)
			n, err := source.Read(buf)
			select {
			case chunks <- chunk{buf[:n], err}:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()
	parser := annexB{emit: emit}
	timer := time.NewTimer(frameIdle)
	defer timer.Stop()
	for {
		select {
		case <-ctx.Done():
			return ctx.Err()
		case part := <-chunks:
			if err := parser.push(part.data); err != nil {
				return err
			}
			if part.err != nil {
				if err := parser.flush(false); err != nil {
					return err
				}
				return part.err
			}
			timer.Reset(frameIdle)
		case <-timer.C:
			if err := parser.flush(true); err != nil {
				return err
			}
		}
	}
}
