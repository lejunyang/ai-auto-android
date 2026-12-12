package assist

// 功能用途：将设备 PNG 转为 JPEG，并在缩小时按源像素的覆盖面积平均，保留文字边缘。

import (
	"bytes"
	"fmt"
	"image"
	"image/draw"
	"image/jpeg"
	"image/png"
)

func makeJPEG(pngData []byte, limit, quality int) (int, int, []byte, error) {
	config, err := png.DecodeConfig(bytes.NewReader(pngData))
	if err != nil {
		return 0, 0, nil, err
	}
	if config.Width <= 0 || config.Height <= 0 || int64(config.Width)*int64(config.Height) > 32*1024*1024 {
		return 0, 0, nil, fmt.Errorf("PNG dimensions exceed the capture budget")
	}
	source, err := png.Decode(bytes.NewReader(pngData))
	if err != nil {
		return 0, 0, nil, err
	}
	w, h := scaledSize(config.Width, config.Height, limit)
	if w != config.Width || h != config.Height {
		source = resizeBox(source, w, h)
	}
	var data bytes.Buffer
	if err := jpeg.Encode(&data, source, &jpeg.Options{Quality: quality}); err != nil {
		return 0, 0, nil, err
	}
	return w, h, data.Bytes(), nil
}

type boxSpan struct {
	start, end  int
	first, last int64
}

func boxSpans(source, target int) []boxSpan {
	spans := make([]boxSpan, target)
	step, pixel := int64(source), int64(target)
	for i := range spans {
		// 用目标长度作为源像素的单位宽度，精确表示两端的分数覆盖。
		lo, hi := int64(i)*step, int64(i+1)*step
		first, last := lo/pixel, (hi-1)/pixel
		spans[i] = boxSpan{int(first), int(last), min(hi, (first+1)*pixel) - lo, hi - last*pixel}
	}
	return spans
}

func resizeBox(source image.Image, w, h int) *image.RGBA {
	size := source.Bounds().Size()
	var pix []byte
	var stride int
	straightAlpha := false
	switch im := source.(type) {
	case *image.NRGBA:
		pix, stride, straightAlpha = im.Pix, im.Stride, true
	case *image.RGBA:
		pix, stride = im.Pix, im.Stride
	default:
		rgba := image.NewRGBA(image.Rectangle{Max: size})
		draw.Draw(rgba, rgba.Bounds(), source, source.Bounds().Min, draw.Src)
		pix, stride = rgba.Pix, rgba.Stride
	}
	dst := image.NewRGBA(image.Rect(0, 0, w, h))
	xSpans, ySpans := boxSpans(size.X, w), boxSpans(size.Y, h)
	area := int64(size.X) * int64(size.Y)
	for y, ys := range ySpans {
		for x, xs := range xSpans {
			var r, g, b, a int64
			for sy := ys.start; sy <= ys.end; sy++ {
				wy := int64(h)
				switch sy {
				case ys.start:
					wy = ys.first
				case ys.end:
					wy = ys.last
				}
				row := pix[sy*stride+xs.start*4:]
				for sx := xs.start; sx <= xs.end; sx++ {
					wx := int64(w)
					switch sx {
					case xs.start:
						wx = xs.first
					case xs.end:
						wx = xs.last
					}
					weight := wx * wy
					pr, pg, pb, pa := int64(row[0]), int64(row[1]), int64(row[2]), int64(row[3])
					// JPEG 不保留 alpha。先统一为预乘色，透明像素的隐藏颜色不会渗入边缘。
					if straightAlpha && pa != 255 {
						pr, pg, pb = (pr*pa+127)/255, (pg*pa+127)/255, (pb*pa+127)/255
					}
					r += pr * weight
					g += pg * weight
					b += pb * weight
					a += pa * weight
					row = row[4:]
				}
			}
			i := y*dst.Stride + x*4
			dst.Pix[i] = byte((r + area/2) / area)
			dst.Pix[i+1] = byte((g + area/2) / area)
			dst.Pix[i+2] = byte((b + area/2) / area)
			dst.Pix[i+3] = byte((a + area/2) / area)
		}
	}
	return dst
}
