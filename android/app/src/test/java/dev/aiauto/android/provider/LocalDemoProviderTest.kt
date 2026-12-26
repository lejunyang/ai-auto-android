package dev.aiauto.android.provider

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 测试用途：验证虚拟屏演示只点已观察到的夹具按钮，避免同名或缺失节点误触。 */
class LocalDemoProviderTest {
    private val fixture = "dev.aiauto.fixture"
    private val prompt = AutomationPrompt(
        task = "演示",
        uiSummary = "Authorized target package: $fixture\n- role=Button id=$fixture:id/click_target flags=clickable",
        virtualDisplay = true,
    )

    @Test
    fun `virtual demo clicks the fixture once between two valid waits`() = runTest {
        val provider = LocalDemoProvider()
        val parser = ProviderActionParser()
        val actions = List(4) { parser.validate(provider.planNextAction(prompt).action) }
        assertEquals(listOf("ui.wait", "ui.click", "ui.wait", "task.finish"), actions.map { it.type })
        val target = actions[1].params.getValue("target").jsonObject
        assertEquals(fixture, target.getValue("packageName").jsonPrimitive.content)
        val selector = target.getValue("selectorCandidates").jsonArray.single().jsonObject
        assertEquals("resourceId", selector.getValue("strategy").jsonPrimitive.content)
        assertEquals("$fixture:id/click_target", selector.getValue("value").jsonPrimitive.content)
        assertEquals("true", selector.getValue("required").jsonPrimitive.content)
    }

    @Test
    fun `virtual demo never launches or clicks another app or a missing fixture button`() = runTest {
        for (summary in listOf(
            "Authorized target package: dev.example.app\n" + prompt.uiSummary,
            prompt.uiSummary.replace("click_target", "click_target_other"),
            "Authorized target package: $fixture\nNo button",
        )) {
            val provider = LocalDemoProvider()
            val actions = List(4) { provider.planNextAction(prompt.copy(uiSummary = summary)).action.type }
            assertTrue(actions.all { it == "ui.wait" || it == "task.finish" })
            assertEquals("task.finish", actions.last())
        }
    }

    @Test
    fun `default display still launches the target before waiting`() = runTest {
        val provider = LocalDemoProvider()
        val primary = prompt.copy(virtualDisplay = false)
        val actions = List(6) { provider.planNextAction(primary).action.type }
        assertEquals(listOf("app.launch", "ui.wait", "ui.wait", "ui.wait", "ui.wait", "task.finish"), actions)
    }
}
