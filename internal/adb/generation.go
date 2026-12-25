package adb

// 功能用途：提供层级快照的界面代号，供动作在执行前核对界面仍是调用方观察到的那一版，防止点到已经变化的界面。

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/xml"
	"errors"
	"io"
	"regexp"
	"strings"
)

// generationPattern 是 HierarchyGeneration 的输出格式，调用方回传时先按它校验。
// h1- 来自层级快照（本文件），s1- 来自虚拟屏语义快照（internal/service/semantic_display.go）。
var generationPattern = regexp.MustCompile(`^(h1|s1)-[0-9a-f]{16}$`)

// generationAttributes 只取决定落点与语义的属性；focused、scrollable 偏移等易抖动的字段不参与，
// 否则光标闪烁或焦点切换都会让代号失效。
var generationAttributes = []string{"package", "class", "resource-id", "text", "content-desc", "bounds", "checked", "selected", "enabled", "display-id"}

// HierarchyGeneration 计算层级 XML 的界面代号。系统界面包（状态栏时钟等）不参与计算。
// 同一界面重复 dump 得到相同代号；节点、文字或位置任一变化时代号不同。
func HierarchyGeneration(document string) (string, error) {
	decoder := xml.NewDecoder(strings.NewReader(document))
	hash := sha256.New()
	skipDepth := 0
	depth := 0
	nodes := 0
	for {
		token, err := decoder.Token()
		if errors.Is(err, io.EOF) {
			break
		}
		if err != nil {
			return "", err
		}
		switch element := token.(type) {
		case xml.StartElement:
			depth++
			if skipDepth > 0 {
				continue
			}
			values := map[string]string{}
			for _, attribute := range element.Attr {
				values[attribute.Name.Local] = attribute.Value
			}
			if values["package"] == "com.android.systemui" {
				skipDepth = depth
				continue
			}
			nodes++
			hash.Write([]byte{'<'})
			hash.Write([]byte(element.Name.Local))
			for _, name := range generationAttributes {
				if value, ok := values[name]; ok {
					hash.Write([]byte{0})
					hash.Write([]byte(name))
					hash.Write([]byte{'='})
					hash.Write([]byte(value))
				}
			}
		case xml.EndElement:
			skipped := skipDepth > 0
			if skipDepth == depth {
				skipDepth = 0
			}
			depth--
			if !skipped {
				hash.Write([]byte{'>'})
			}
		}
	}
	if nodes == 0 {
		return "", errors.New("hierarchy has no elements")
	}
	return "h1-" + hex.EncodeToString(hash.Sum(nil))[:16], nil
}

// ValidGeneration 判断字符串是否是层级（h1-）或语义快照（s1-）界面代号的格式。
func ValidGeneration(value string) bool {
	return generationPattern.MatchString(value)
}
