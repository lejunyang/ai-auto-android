package mcpserver

// 测试用途：验证 MCP 的建屏工具不接受锁屏挂机与声音屏开关，只有操作员 CLI 能创建这两种虚拟屏；MCP 也没有任何声音工具。

import (
	"context"
	"encoding/json"
	"strings"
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
	for _, name := range []string{"whenLocked", "allowWhenLocked", "allow-when-locked", "audio", "virtualAudio", "virtual-audio"} {
		if _, ok := schema.Properties[name]; ok {
			t.Fatalf("MCP exposes %s", name)
		}
	}
}

func TestMCPHasNoAudioTool(t *testing.T) {
	session := connectClient(t, &displayAutomationFake{})
	listed, err := session.ListTools(context.Background(), nil)
	if err != nil {
		t.Fatal(err)
	}
	for _, tool := range listed.Tools {
		raw, _ := json.Marshal(tool.InputSchema)
		if strings.Contains(strings.ToLower(tool.Name), "audio") || strings.Contains(strings.ToLower(string(raw)), "audio") {
			t.Fatalf("MCP exposes audio through %s", tool.Name)
		}
	}
}
