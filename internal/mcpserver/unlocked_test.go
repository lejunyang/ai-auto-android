package mcpserver

// 测试用途：验证 MCP 的建屏工具不接受锁屏挂机开关，只有操作员 CLI 能创建锁屏时仍可操作的虚拟屏。

import (
	"encoding/json"
	"testing"
)

func TestDisplayCreateSchemaHasNoLockedOption(t *testing.T) {
	var schema struct {
		Properties           map[string]any `json:"properties"`
		AdditionalProperties *bool          `json:"additionalProperties"`
	}
	if err := json.Unmarshal(displayManagementSchema("create"), &schema); err != nil {
		t.Fatal(err)
	}
	if schema.AdditionalProperties == nil || *schema.AdditionalProperties {
		t.Fatal("create schema must reject unknown properties")
	}
	for _, name := range []string{"whenLocked", "allowWhenLocked", "allow-when-locked"} {
		if _, ok := schema.Properties[name]; ok {
			t.Fatalf("MCP exposes %s", name)
		}
	}
}
