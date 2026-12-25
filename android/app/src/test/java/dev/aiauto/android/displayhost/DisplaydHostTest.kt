package dev.aiauto.android.displayhost

/**
 * 测试用途：验证手机端启动 displayd 的前提检查、身份核对、启动与停止流程，以及不接触来历不明的进程。
 */

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplaydHostTest {
    private class FakeDevice(
        override val uid: Int = 2000,
        override val apiLevel: Int = 35,
        var running: Boolean = false,
    ) : HelperDevice {
        val log = mutableListOf<String>()
        var peerUid = 2000
        var processName = "aactl-displayd"
        var camera = false
        var installed: String? = null
        var startsAfter = 2
        var shutdown = """{"id":1,"ok":true,"result":{"stopped":true}}"""
        private var launchedAt = -1
        private var pauses = 0

        override fun request(method: String): HelperReply? {
            if (launchedAt >= 0 && pauses - launchedAt >= startsAfter) running = true
            if (!running) return null
            log += method
            val line = when (method) {
                "hello" -> """{"id":1,"ok":true,"result":{"protocolVersion":2,"capabilities":{"virtualCamera":$camera}}}"""
                "display.list" -> """{"id":1,"ok":true,"result":{"displays":[{"displayId":2},{"displayId":3}]}}"""
                else -> shutdown.also { if ("\"ok\":true" in it) { running = false; launchedAt = -1 } }
            }
            return HelperReply(peerUid, 42, processName, line)
        }

        override fun installedDigest() = installed
        override fun bundledDigest() = "bundled"
        override fun install() { log += "install"; installed = "bundled" }
        override fun launch() { log += "launch"; launchedAt = pauses }
        override fun removeFiles() { log += "remove"; installed = null }
        override fun pause(milliseconds: Long) { pauses++ }
    }

    @Test
    fun `start installs the bundled helper then waits until it answers`() {
        val device = FakeDevice()
        val report = DisplaydHost(device).start()
        assertEquals(HelperState.RUNNING, report.state)
        assertEquals(42, report.pid)
        assertEquals(2, report.displays)
        assertTrue(report.sameBuild)
        assertNull(report.errorCode)
        assertEquals(listOf("install", "launch"), device.log.take(2))
    }

    @Test
    fun `a running helper is left alone and its build is compared`() {
        val device = FakeDevice(running = true).apply { installed = "from-computer" }
        val report = DisplaydHost(device).start()
        assertEquals(HelperState.RUNNING, report.state)
        assertFalse(report.sameBuild)
        assertFalse("install" in device.log || "launch" in device.log)
    }

    @Test
    fun `start reports a helper that never becomes ready`() {
        val report = DisplaydHost(FakeDevice().apply { startsAfter = Int.MAX_VALUE }).start()
        assertEquals(HelperState.STOPPED, report.state)
        assertEquals("START_FAILED", report.errorCode)
    }

    @Test
    fun `a foreign listener is neither trusted nor stopped nor replaced`() {
        for (configure in listOf<FakeDevice.() -> Unit>({ peerUid = 10123 }, { processName = "imposter" })) {
            val device = FakeDevice(running = true).apply(configure)
            for (report in listOf(DisplaydHost(device).status(), DisplaydHost(device).start(), DisplaydHost(device).stop())) {
                assertEquals(HelperState.FOREIGN, report.state)
                assertEquals("IDENTITY_MISMATCH", report.errorCode)
            }
            assertEquals(setOf("hello"), device.log.toSet())
        }
    }

    @Test
    fun `only shell identity on a supported release may act`() {
        val root = FakeDevice(uid = 0)
        assertEquals("UNSUPPORTED_IDENTITY", DisplaydHost(root).start().errorCode)
        val old = FakeDevice(apiLevel = 32)
        assertEquals("UNSUPPORTED_API", DisplaydHost(old).start().errorCode)
        assertTrue(root.log.isEmpty() && old.log.isEmpty())
    }

    @Test
    fun `stop waits for the helper to exit before removing its files`() {
        val device = FakeDevice(running = true)
        val report = DisplaydHost(device).stop()
        assertEquals(HelperState.STOPPED, report.state)
        assertNull(report.errorCode)
        assertEquals("remove", device.log.last())
        assertEquals(HelperState.STOPPED, DisplaydHost(FakeDevice()).stop().state)
    }

    @Test
    fun `a refused stop keeps the helper and its files`() {
        val device = FakeDevice(running = true).apply {
            shutdown = """{"id":1,"ok":false,"error":{"code":"VIRTUAL_CAMERA_BUSY","message":"in use"}}"""
        }
        val report = DisplaydHost(device).stop()
        assertEquals(HelperState.RUNNING, report.state)
        assertEquals("VIRTUAL_CAMERA_BUSY", report.errorCode)
        assertFalse("remove" in device.log)
    }

    @Test
    fun `a camera helper must be stopped from the computer`() {
        val device = FakeDevice(running = true).apply { camera = true }
        val report = DisplaydHost(device).stop()
        assertEquals("CAMERA_MODE", report.errorCode)
        assertFalse("shutdown" in device.log)
    }

    @Test
    fun `malformed replies become a report instead of an exception`() {
        val device = object : HelperDevice by FakeDevice() {
            override fun request(method: String) = HelperReply(2000, 1, "aactl-displayd", "")
        }
        assertEquals("HOST_FAILED", DisplaydHost(device).status().errorCode)
    }

    @Test
    fun `the launch command matches the computer side`() {
        assertEquals(
            "CLASSPATH=/data/local/tmp/aactl-displayd.apk nohup app_process / --nice-name=aactl-displayd " +
                "dev.aiauto.displayd.Main </dev/null >/data/local/tmp/aactl-displayd.log 2>&1 &",
            DisplaydHost.LAUNCH_COMMAND,
        )
    }

    @Test
    fun `reports survive the trip between processes`() {
        val report = DisplayHostReport(HelperState.RUNNING, 7, 1, sameBuild = false, cameraMode = true, errorCode = "X", message = "说明")
        assertEquals(report, DisplayHostReport.decode(report.encode()))
    }
}
