package adb

// 功能用途：解析逻辑显示 0 的几何和归属，为截图和实时录像选择同一块物理屏。

import (
	"context"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/lejunyang/ai-auto-android/internal/apperr"
	"github.com/lejunyang/ai-auto-android/internal/process"
)

var (
	physicalDisplay  = regexp.MustCompile(`(?m)^Display ([0-9]+) \(HWC display [0-9]+\):`)
	displayViewport  = regexp.MustCompile(`DisplayViewport\{[^}]+\}`)
	activeViewport   = regexp.MustCompile(`\bisActive=true\b`)
	invalidViewport  = regexp.MustCompile(`\bvalid=false\b`)
	primaryViewport  = regexp.MustCompile(`\bdisplayId=0\b`)
	viewportID       = regexp.MustCompile(`\buniqueId='local:([0-9]+)'`)
	viewportRotation = regexp.MustCompile(`\borientation=([0-3])\b`)
	viewportSize     = regexp.MustCompile(`\blogicalFrame=Rect\(0,\s*0\s*-\s*(\d+),\s*(\d+)\)`)
	primaryInfo      = regexp.MustCompile(`\bdisplayId 0,`)
	infoSize         = regexp.MustCompile(`\breal (\d+) x (\d+),`)
	infoRotation     = regexp.MustCompile(`\brotation ([0-3]),`)
)

// PrimaryDisplay 描述逻辑显示 0 的像素空间和抓屏目标。已确认单屏时沿用 ADB 默认屏。
type PrimaryDisplay struct {
	Width, Height, Rotation int
	PhysicalID              string
	SinglePhysical          bool
}

// PrimaryDisplay 读取当前方向和尺寸。物理屏状态未知时，由截图入口启用设备端 stderr 重定向。
func (c *Client) PrimaryDisplay(ctx context.Context, serial string) (PrimaryDisplay, error) {
	if err := ValidateSerial(serial); err != nil {
		return PrimaryDisplay{}, err
	}
	screen := c.probePrimaryDisplay(ctx, serial, true)
	if screen.Width > 0 && screen.Height > 0 {
		return screen, nil
	}
	return PrimaryDisplay{}, apperr.New(apperr.CodeActionFailed, "The primary screen dimensions and rotation could not be read from ADB.", true, nil)
}

func (c *Client) probePrimaryDisplay(ctx context.Context, serial string, geometry bool) PrimaryDisplay {
	options := process.Options{Timeout: 3 * time.Second, MaxOutput: 2 * 1024 * 1024}
	surface, err := c.run(ctx, []string{"-s", serial, "shell", "dumpsys", "SurfaceFlinger", "--display-id"}, options)
	ids := make(map[string]bool)
	if err == nil && !surface.OutputTruncated {
		for _, match := range physicalDisplay.FindAllSubmatch(surface.Stdout, -1) {
			if _, err := strconv.ParseUint(string(match[1]), 10, 64); err == nil {
				ids[string(match[1])] = true
			}
		}
	}
	screen := PrimaryDisplay{SinglePhysical: len(ids) == 1}
	if !geometry && len(ids) < 2 {
		return screen
	}
	display, err := c.run(ctx, []string{"-s", serial, "shell", "dumpsys", "display"}, options)
	if err != nil || display.OutputTruncated {
		return screen
	}
	dump := string(display.Stdout)
	for _, viewport := range displayViewport.FindAllString(dump, -1) {
		if !activeViewport.MatchString(viewport) || !primaryViewport.MatchString(viewport) || invalidViewport.MatchString(viewport) {
			continue
		}
		if id := viewportID.FindStringSubmatch(viewport); len(ids) > 1 && id != nil && ids[id[1]] {
			screen.PhysicalID = id[1]
		}
		readDisplayGeometry(&screen, viewport, viewportSize, viewportRotation)
		break
	}
	if geometry && screen.Width == 0 {
		// DisplayInfo 的 real 和 rotation 是逻辑尺寸，优先于未应用 WMS 覆写的 base 值。
		for _, prefix := range []string{"mOverrideDisplayInfo=", "mBaseDisplayInfo=", "mDisplayInfo="} {
			for _, line := range strings.Split(dump, "\n") {
				if strings.Contains(line, prefix+"DisplayInfo{") && primaryInfo.MatchString(line) &&
					readDisplayGeometry(&screen, line, infoSize, infoRotation) {
					return screen
				}
			}
		}
	}
	return screen
}

func readDisplayGeometry(screen *PrimaryDisplay, value string, size, rotation *regexp.Regexp) bool {
	dims, rot := size.FindStringSubmatch(value), rotation.FindStringSubmatch(value)
	if dims == nil || rot == nil {
		return false
	}
	w, _ := strconv.Atoi(dims[1])
	h, _ := strconv.Atoi(dims[2])
	if w <= 0 || h <= 0 || w > maxCoordinate || h > maxCoordinate {
		return false
	}
	screen.Width, screen.Height = w, h
	screen.Rotation = int(rot[1][0] - '0')
	return true
}
