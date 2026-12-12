package assist

// 测试用途：验证 JPEG 面积平均的整数和分数覆盖率，以及非整数倍率的输出尺寸。

import (
	"bytes"
	"image"
	"image/color"
	"image/jpeg"
	"image/png"
	"testing"
)

func TestResizeBoxAveragesPixels(t *testing.T) {
	bounds := image.Rect(3, 5, 5, 7)
	for _, source := range []interface {
		image.Image
		Set(int, int, color.Color)
	}{
		image.NewRGBA(bounds),
		image.NewNRGBA(bounds),
		image.NewGray(bounds),
	} {
		for i, gray := range []uint8{0, 40, 80, 120} {
			source.Set(3+i%2, 5+i/2, color.Gray{Y: gray})
		}
		got := resizeBox(source, 1, 1).RGBAAt(0, 0)
		if got != (color.RGBA{60, 60, 60, 255}) {
			t.Errorf("resizeBox(%T) = %v", source, got)
		}
	}
}

func TestResizeBoxFractionalCoverageAndJPEGSize(t *testing.T) {
	source := image.NewRGBA(image.Rect(0, 0, 3, 2))
	for y := range 2 {
		for x, gray := range []uint8{0, 120, 240} {
			source.SetRGBA(x, y, color.RGBA{gray, gray, gray, 255})
		}
	}
	// 每个目标像素覆盖一个整像素和中间源像素的一半。
	out := resizeBox(source, 2, 1)
	if out.RGBAAt(0, 0).R != 40 || out.RGBAAt(1, 0).R != 200 {
		t.Fatalf("fractional averages = %v", out.Pix)
	}

	var encoded bytes.Buffer
	if err := png.Encode(&encoded, image.NewRGBA(image.Rect(0, 0, 7, 11))); err != nil {
		t.Fatal(err)
	}
	w, h, data, err := makeJPEG(encoded.Bytes(), 5, 70)
	if err != nil || w != 3 || h != 5 {
		t.Fatalf("size = %dx%d, err = %v", w, h, err)
	}
	conf, err := jpeg.DecodeConfig(bytes.NewReader(data))
	if err != nil || conf.Width != w || conf.Height != h {
		t.Fatalf("jpeg config = %v, err = %v", conf, err)
	}
}
