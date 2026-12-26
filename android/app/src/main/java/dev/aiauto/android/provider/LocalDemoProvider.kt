package dev.aiauto.android.provider

/**
 * 功能用途：本地演示 Provider，在没有真实 AI 服务时跑通完整会话 UI/流程。
 *
 * 安全边界：
 * - 仅用于 debug/test 变体和 UI 流程验证，不发起任何网络请求，不接触真实 API key。
 * - 演示动作与远程动作同样接受解析和风险判断，不绕过确认流程。
 * - 目标包名从 prompt.uiSummary 中提取，与会话授权范围一致，不越权操作其他应用。
 *
 * 主屏保留原有启动序列，虚拟屏只操作已经打开的调试夹具。
 */

import dev.aiauto.android.BuildConfig
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class LocalDemoProvider : AutomationProvider {

    // 演示动作步骤计数器：每次 planNextAction 调用推进一步。
    private var step = 0

    override suspend fun planNextAction(prompt: AutomationPrompt): ProviderResult {
        val targetPackage = extractTargetPackage(prompt.uiSummary) ?: DEFAULT_TARGET_PACKAGE
        val action = if (prompt.virtualDisplay) {
            virtualAction(targetPackage, prompt.uiSummary)
        } else {
            primaryAction(targetPackage)
        }
        step++
        return ProviderResult(
            action = action,
            rawContent = "local-demo step=${step - 1} type=${action.type}",
        )
    }

    private fun primaryAction(targetPackage: String): ProviderAction =
        when (step) {
            0 -> ProviderAction(
                type = "app.launch",
                params = JsonObject(
                    mapOf("packageName" to JsonPrimitive(targetPackage)),
                ),
            )
            in 1..4 -> ProviderAction(
                type = "ui.wait",
                params = JsonObject(
                    mapOf(
                        "kind" to JsonPrimitive("duration"),
                        "durationMs" to JsonPrimitive(2500),
                    ),
                ),
            )
            else -> ProviderAction(
                type = "task.finish",
                params = JsonObject(emptyMap()),
            )
        }

    private fun virtualAction(targetPackage: String, summary: String): ProviderAction {
        // 不从任意页面推测可点击目标，只对本步可见的调试夹具按钮发一次精确请求。
        if (!BuildConfig.DEBUG || targetPackage != FIXTURE || " id=$CLICK_TARGET " !in summary) {
            return ProviderAction("task.finish", JsonObject(emptyMap()))
        }
        return when (step) {
            0, 2 -> ProviderAction(
                "ui.wait",
                buildJsonObject {
                    put("kind", "uiStable")
                    put("operator", "stable")
                    put("stableDurationMs", 5_000)
                },
            )
            1 -> ProviderAction(
                "ui.click",
                buildJsonObject {
                    putJsonObject("target") {
                        put("packageName", FIXTURE)
                        putJsonArray("selectorCandidates") {
                            addJsonObject {
                                put("strategy", "resourceId")
                                put("value", CLICK_TARGET)
                                put("weight", 1.0)
                                put("required", true)
                            }
                        }
                    }
                },
            )
            else -> ProviderAction("task.finish", JsonObject(emptyMap()))
        }
    }

    override suspend fun testConnection(): ProviderConnectionResult =
        ProviderConnectionResult.Success

    // 从 uiSummary 中提取 "Authorized target package: <pkg>"。
    private fun extractTargetPackage(uiSummary: String): String? {
        val match = TARGET_PACKAGE_REGEX.find(uiSummary)
        return match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val FIXTURE = "dev.aiauto.fixture"
        private const val CLICK_TARGET = "$FIXTURE:id/click_target"

        // 默认目标包：时钟，模拟器中必然存在且可启动，无敏感数据。
        private const val DEFAULT_TARGET_PACKAGE = "com.google.android.deskclock"
        private val TARGET_PACKAGE_REGEX = Regex("Authorized target package:\\s*(\\S+)")
    }
}
