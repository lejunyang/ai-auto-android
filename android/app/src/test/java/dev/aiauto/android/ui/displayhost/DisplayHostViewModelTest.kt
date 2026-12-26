package dev.aiauto.android.ui.displayhost

/** 测试用途：验证虚拟屏服务页只在前提齐全时调用 Shizuku，授权撤销后清空旧状态，操作不会并发。 */

import dev.aiauto.android.displayhost.DisplayHostPort
import dev.aiauto.android.displayhost.DisplayHostReport
import dev.aiauto.android.displayhost.HelperState
import dev.aiauto.android.displayhost.IDisplayHost
import dev.aiauto.android.displayhost.ShizukuAvailability
import dev.aiauto.android.displayhost.ShizukuFacts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DisplayHostViewModelTest {
    private class FakePort(var facts: ShizukuFacts) : DisplayHostPort {
        var calls = 0
        var requests = 0
        var closed = 0
        var answer: suspend () -> DisplayHostReport = { DisplayHostReport(HelperState.STOPPED) }
        lateinit var changed: () -> Unit
        override fun facts() = facts
        override fun observe(onChange: () -> Unit): AutoCloseable { changed = onChange; return AutoCloseable { closed++ } }
        override fun requestPermission() { requests++ }
        override suspend fun call(operation: (IDisplayHost) -> String): DisplayHostReport { calls++; return answer() }
        override fun release() { closed++ }
    }

    private val granted = ShizukuFacts(35, managerInstalled = true, binderAlive = true, version = 13, uid = 2000, granted = true)

    @Before fun useTestDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())
    @After fun restoreDispatcher() = Dispatchers.resetMain()

    @Test
    fun `nothing is called until permission arrives`() {
        val port = FakePort(granted.copy(granted = false))
        val model = DisplayHostViewModel(port)
        model.start(); model.stop(); model.refresh()
        assertEquals(0, port.calls)
        model.requestPermission()
        assertEquals(1, port.requests)
        port.facts = granted
        port.changed()
        assertEquals(ShizukuAvailability.READY, model.state.value.availability)
        assertEquals(HelperState.STOPPED, model.state.value.report?.state)
    }

    @Test
    fun `losing Shizuku drops the old helper state`() {
        val port = FakePort(granted).apply { answer = { DisplayHostReport(HelperState.RUNNING, pid = 9) } }
        val model = DisplayHostViewModel(port)
        assertEquals(9, model.state.value.report?.pid)
        port.facts = granted.copy(binderAlive = false)
        port.changed()
        assertEquals(ShizukuAvailability.NOT_RUNNING, model.state.value.availability)
        assertNull(model.state.value.report)
    }

    @Test
    fun `operations do not overlap`() {
        val port = FakePort(granted)
        val model = DisplayHostViewModel(port)
        val gate = CompletableDeferred<DisplayHostReport>()
        port.answer = { gate.await() }
        val before = port.calls
        model.start(); model.stop(); model.start()
        assertTrue(model.state.value.busy)
        assertEquals(before + 1, port.calls)
        gate.complete(DisplayHostReport(HelperState.RUNNING, pid = 1))
        assertFalse(model.state.value.busy)
        assertEquals(HelperState.RUNNING, model.state.value.report?.state)
    }

    @Test
    fun `a failed connection is shown and can be retried`() {
        val port = FakePort(granted).apply { answer = { error("Shizuku 没有响应") } }
        val model = DisplayHostViewModel(port)
        assertEquals("Shizuku 没有响应", model.state.value.failure)
        assertNull(model.state.value.report)
        port.answer = { DisplayHostReport(HelperState.STOPPED) }
        model.refresh()
        assertNull(model.state.value.failure)
        assertEquals(HelperState.STOPPED, model.state.value.report?.state)
    }

    @Test
    fun `a revoked permission during a call does not restore the report`() {
        val port = FakePort(granted)
        val model = DisplayHostViewModel(port)
        val gate = CompletableDeferred<DisplayHostReport>()
        port.answer = { gate.await() }
        model.start()
        port.facts = granted.copy(granted = false)
        port.changed()
        gate.complete(DisplayHostReport(HelperState.RUNNING, pid = 1))
        assertEquals(ShizukuAvailability.NEEDS_PERMISSION, model.state.value.availability)
        assertNull(model.state.value.report)
        assertFalse(model.state.value.busy)
    }
}
