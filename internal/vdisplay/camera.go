// Package vdisplay 管理操作员启用的虚拟摄像头与有界图片、视频传输，模型不接触主机文件路径。
package vdisplay

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"image"
	_ "image/jpeg"
	"io"
	"os"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/adb"
	"github.com/lejunyang/ai-auto-android/internal/apperr"
)

// CameraHost 只对操作员路径开放固定关联与临时图片、视频操作，不扩展任意 shell 能力。
type CameraHost interface {
	EnsureCameraAssociation(context.Context, string) (adb.CameraAssociation, error)
	CleanupCameraAssociation(context.Context, string, int) error
	StartDisplaydCamera(context.Context, string, adb.CameraAssociation) error
	PushCameraMedia(context.Context, string, string, string) error
	RemoveCameraMedia(context.Context, string, string) error
	CleanupCameraMedia(context.Context, string) error
}

// CameraAssociationReader 独立提供操作员保留关联时的只读查询，不改变既有清理接口。
type CameraAssociationReader interface {
	FindCameraAssociation(context.Context, string, int) (adb.CameraAssociation, error)
}

// KeptCameraAssociation 仅报告实际读到的关联，不能用请求中的意图冒充已保留。
type KeptCameraAssociation struct {
	UserID int `json:"userId"`
	ID     int `json:"id"`
}

// StopKeepingCameraAssociation 仅供操作员显式保留关联，普通模式运行helper忽略此请求。
func (c *Client) StopKeepingCameraAssociation(ctx context.Context, serial string) (StopResult, error) {
	return c.stop(ctx, serial, true, -1)
}

// cameraStartFailure 保留原错误码/原因链，同时明确新建或既有关联的处理结果，不隐瞒清理失败。
func cameraStartFailure(cause error, stopped StopResult, stopErr error, association adb.CameraAssociation, associationErr error) error {
	// 停止过程暂存的kept字段不是最终状态；最终保留/删除只由cameraAssociation.action说明。
	stopped.KeptCameraAssociation = nil
	action, message := "kept", "pre-existing camera association left unchanged; use display stop without --keep-camera-association to remove it"
	if association.Created {
		if !stopped.Stopped {
			message = "new camera association left unchanged because helper has not safely stopped; release the application camera then retry stop. Do not kill the helper"
		} else if associationErr != nil {
			action, message = "removeFailed", "new camera association removal failed; inspect details"
		} else {
			action, message = "removed", "new camera association removed"
		}
	}
	joined := errors.Join(cause, stopErr, associationErr)
	code, retryable := apperr.CodeInternal, false
	var original *apperr.Error
	if errors.As(joined, &original) {
		code, retryable = original.Code, original.Retryable
	}
	var stopFailure *apperr.Error
	if errors.As(stopErr, &stopFailure) && stopFailure.Code == apperr.CodeVirtualCameraBusy {
		code, retryable = stopFailure.Code, true
	}
	failure := apperr.Wrap(code, "Camera helper start failed; "+message+".", retryable, joined)
	failure.Details = map[string]any{
		"startError": cause.Error(), "helperCleanup": stopped,
		"cameraAssociation": map[string]any{"userId": association.UserID, "id": association.ID, "created": association.Created, "action": action},
	}
	if stopErr != nil {
		failure.Details["helperCleanupError"] = stopErr.Error()
	}
	if associationErr != nil {
		failure.Details["associationCleanupError"] = associationErr.Error()
	}
	return failure
}

// CameraInfo 如实报告设备归属和逐流绘制状态；无流时 Streams 为空数组。
type CameraInfo struct {
	CameraID           string         `json:"cameraId"`
	VirtualDeviceID    int            `json:"virtualDeviceId"`
	Streams            []CameraStream `json:"streams"`
	Availability       string         `json:"availability,omitempty"`
	AvailabilityReason *string        `json:"availabilityReason,omitempty"`
	ReleasePending     bool           `json:"releasePending,omitempty"`
	// Source 是当前画面来源 none/image/video；旧 helper 不报告时留空。
	Source string       `json:"source,omitempty"`
	Video  *CameraVideo `json:"video,omitempty"`
}

// CameraVideo 是视频来源的播放状态；state 为 playing、paused（没有应用取流）、ended 或 failed。
type CameraVideo struct {
	Width      int     `json:"width"`
	Height     int     `json:"height"`
	DurationMS int64   `json:"durationMs"`
	Loop       bool    `json:"loop"`
	State      string  `json:"state"`
	Frames     int64   `json:"frames"`
	Loops      int64   `json:"loops"`
	Error      *string `json:"error"`
}

// CameraStream 是实际流的渲染诊断，不将注册成功等同于画面读回成功。
type CameraStream struct {
	StreamID int     `json:"streamId"`
	Width    int     `json:"width"`
	Height   int     `json:"height"`
	Frames   int64   `json:"frames"`
	Error    *string `json:"error"`
}

// CameraImageResult 确认指定虚拟屏已接收新图片，不声称应用已消费该帧。
type CameraImageResult struct {
	DisplayID int  `json:"displayId"`
	ImageSet  bool `json:"imageSet"`
}

// CameraVideoResult 确认首帧已在设备上解码并换上，不声称应用已看到画面。
type CameraVideoResult struct {
	DisplayID  int   `json:"displayId"`
	VideoSet   bool  `json:"videoSet"`
	Width      int   `json:"width"`
	Height     int   `json:"height"`
	DurationMS int64 `json:"durationMs"`
	Loop       bool  `json:"loop"`
}

func cameraNotEnabled() error {
	return apperr.New(apperr.CodeVirtualCameraNotEnabled, "Helper does not expose virtual camera. Operator must stop and restart with aactl display start --device SERIAL --virtual-camera (rebuild an older helper).", false, nil)
}

// StartWithCamera 仅由操作员 CLI 显式调用；已有普通 helper 不会被悄悄改为摄像头模式。
func (c *Client) StartWithCamera(ctx context.Context, serial, helper string) (Hello, error) {
	return c.start(ctx, serial, helper, true)
}

// CreateWithCamera 仅增加 back 枚举；普通屏继续使用原来的 Create 与线协议字段。
func (c *Client) CreateWithCamera(ctx context.Context, serial string, width, height, dpi int, focus, camera string) (Screen, error) {
	if camera == "" {
		return c.Create(ctx, serial, width, height, dpi, focus)
	}
	if camera != "back" {
		return Screen{}, apperr.New(apperr.CodeInvalidArgument, "camera must be back", false, nil)
	}
	focus, err := NormalizeFocus(focus)
	if err != nil {
		return Screen{}, err
	}
	if !dimensions(width, height, dpi) {
		return Screen{}, apperr.New(apperr.CodeInvalidArgument, "width/height must be 128..2048, dpi 72..640", false, nil)
	}
	var r Screen
	_, err = c.call(ctx, serial, "display.create", map[string]any{"width": width, "height": height, "dpi": dpi, "focus": focus, "camera": camera}, &r)
	if err == nil && (r.DisplayID <= 0 || r.Width != width || r.Height != height || r.DPI != dpi || r.Focus != focus || r.Camera != camera) {
		err = protocolError("Invalid camera display result")
	}
	return r, err
}

const (
	maxCameraImage = 8 * 1024 * 1024
	maxCameraVideo = 64 * 1024 * 1024
)

// Android Display.getFlags()结果命名空间，不能用于VirtualDisplayConfig的请求标志。
const (
	androidDisplayFlagSecure                = 0x0002
	androidDisplayFlagOwnFocus              = 0x0800
	androidDisplayFlagStealTopFocusDisabled = 0x1000
)

func invalidImage(reason string) error {
	return apperr.New(apperr.CodeCameraImageInvalid, reason, false, nil)
}

// cameraImage 固定读取一次并检查解码预算；push 使用快照，避免校验与传输之间源文件变化。
func cameraImage(path string) ([]byte, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, invalidImage("Cannot open local camera image")
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() < 1 || info.Size() > maxCameraImage {
		return nil, invalidImage("Camera image must be a regular PNG/JPEG file <= 8 MiB")
	}
	data, err := io.ReadAll(io.LimitReader(file, maxCameraImage+1))
	if err != nil || len(data) > maxCameraImage {
		return nil, invalidImage("Cannot read camera image within 8 MiB budget")
	}
	config, format, err := image.DecodeConfig(bytes.NewReader(data))
	if err != nil || (format != "png" && format != "jpeg") || config.Width < 1 || config.Height < 1 || config.Width > 4096 || config.Height > 4096 {
		return nil, invalidImage("Expected PNG/JPEG with decoded dimensions 1..4096")
	}
	if _, _, err = image.Decode(bytes.NewReader(data)); err != nil {
		return nil, invalidImage("Camera image decoding failed")
	}
	return data, nil
}

// cameraVideo 把本机视频复制成快照并检查大小与容器标志；编码、尺寸与时长只有设备能准确读出，由 helper 核对。
func cameraVideo(path string, snapshot io.Writer) error {
	invalid := func(reason string) error { return apperr.New(apperr.CodeCameraVideoInvalid, reason, false, nil) }
	file, err := os.Open(path)
	if err != nil {
		return invalid("Cannot open local camera video")
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil || !info.Mode().IsRegular() || info.Size() < 12 || info.Size() > maxCameraVideo {
		return invalid("Camera video must be a regular MP4 file <= 64 MiB")
	}
	header := make([]byte, 12)
	if _, err = io.ReadFull(file, header); err != nil || string(header[4:8]) != "ftyp" {
		return invalid("Expected an MP4 file (H.264 or H.265, up to 1920x1080 and 10 minutes)")
	}
	size, err := io.Copy(snapshot, io.LimitReader(io.MultiReader(bytes.NewReader(header), file), maxCameraVideo+1))
	if err != nil || size > maxCameraVideo {
		return invalid("Cannot read camera video within 64 MiB budget")
	}
	return nil
}

// SetCameraImage 在已验证目标与能力后传输快照，任何失败都用同一随机路径清理，绝不回退主屏。
func (c *Client) SetCameraImage(ctx context.Context, serial string, id int, path string) (result CameraImageResult, returnErr error) {
	err := c.sendCameraMedia(ctx, serial, id, "virtualCamera", ".img", func(snapshot io.Writer) error {
		data, err := cameraImage(path)
		if err == nil {
			_, err = snapshot.Write(data)
		}
		return err
	}, func(remote string) error {
		_, err := c.call(ctx, serial, "camera.setImage", map[string]any{"displayId": id, "path": remote}, &result)
		if err == nil && (result.DisplayID != id || !result.ImageSet) {
			err = protocolError("Invalid camera image response")
		}
		return err
	})
	return result, err
}

// SetCameraVideo 与图片走同一条传输与清理路径；默认循环，once 时停在最后一帧。
func (c *Client) SetCameraVideo(ctx context.Context, serial string, id int, path string, once bool) (result CameraVideoResult, returnErr error) {
	playback := "loop"
	if once {
		playback = "once"
	}
	err := c.sendCameraMedia(ctx, serial, id, "cameraVideo", ".mp4", func(snapshot io.Writer) error {
		return cameraVideo(path, snapshot)
	}, func(remote string) error {
		_, err := c.call(ctx, serial, "camera.setVideo", map[string]any{"displayId": id, "path": remote, "playback": playback}, &result)
		if err == nil && (result.DisplayID != id || !result.VideoSet || result.Loop == once || result.Width <= 0 || result.Height <= 0) {
			err = protocolError("Invalid camera video response")
		}
		return err
	})
	return result, err
}

// sendCameraMedia 依次校验本机文件、能力与归属，再推送快照并交给 apply；无论成败都清理本机与设备上的临时文件。
func (c *Client) sendCameraMedia(ctx context.Context, serial string, id int, capability, extension string, snapshot func(io.Writer) error, apply func(string) error) (returnErr error) {
	if err := displayID(id); err != nil {
		return err
	}
	if err := adb.ValidateSerial(serial); err != nil {
		return err
	}
	file, err := os.CreateTemp("", "aactl-camera-*"+extension)
	if err != nil {
		return err
	}
	defer func() { returnErr = errors.Join(returnErr, os.Remove(file.Name())) }()
	snapshotErr := snapshot(file)
	closeErr := file.Close()
	if snapshotErr != nil {
		return snapshotErr
	}
	if closeErr != nil {
		return closeErr
	}
	var hello Hello
	if _, err = c.call(ctx, serial, "hello", nil, &hello); err != nil {
		return err
	}
	if !hello.Capabilities["virtualCamera"] {
		return cameraNotEnabled()
	}
	if !hello.Capabilities[capability] {
		return apperr.New(apperr.CodeVirtualCameraUnavailable, "Helper does not support this camera source. Operator must stop it, then start the helper that matches this aactl build.", false, map[string]any{"capability": capability})
	}
	list, err := c.List(ctx, serial)
	if err != nil {
		return err
	}
	owned := false
	for _, screen := range list.Displays {
		if screen.DisplayID == id {
			owned = true
			if screen.Camera != "back" {
				return cameraNotEnabled()
			}
			break
		}
	}
	if !owned {
		return apperr.New(apperr.CodeDisplayNotFound, "Display is not owned by this helper", false, nil)
	}
	host, ok := c.host.(CameraHost)
	if !ok {
		return cameraNotEnabled()
	}
	var uuid [16]byte
	if _, err = rand.Read(uuid[:]); err != nil {
		return err
	}
	uuid[6] = (uuid[6] & 15) | 64
	uuid[8] = (uuid[8] & 63) | 128
	remote := fmt.Sprintf("/data/local/tmp/aactl-camera-%x-%x-%x-%x-%x%s", uuid[:4], uuid[4:6], uuid[6:8], uuid[8:10], uuid[10:], extension)
	defer func() {
		cleanup, cancel := context.WithTimeout(context.WithoutCancel(ctx), 5*time.Second)
		defer cancel()
		returnErr = errors.Join(returnErr, host.RemoveCameraMedia(cleanup, serial, remote))
	}()
	if err = host.PushCameraMedia(ctx, serial, file.Name(), remote); err != nil {
		return err
	}
	return apply(remote)
}
