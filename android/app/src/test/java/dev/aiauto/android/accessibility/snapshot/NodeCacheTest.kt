package dev.aiauto.android.accessibility.snapshot

/**
 * 测试用途：验证每次读取窗口前都先清空框架节点缓存，防止点按之后仍返回旧界面；覆盖有无 clearCache() 的两类系统版本。
 */

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.util.SparseArray
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import org.junit.Test

class NodeCacheTest {
    private val info = mockk<AccessibilityServiceInfo>()
    private val service = mockk<AccessibilityService>(relaxed = true) {
        every { serviceInfo } returns info
        every { windows } returns emptyList()
        every { windowsOnAllDisplays } returns SparseArray()
    }

    @Test
    fun `api 33 clears the cache before reading main display windows`() {
        WindowSnapshotter(sdkInt = 33).snapshotWindows(service)

        verifyOrder {
            service.clearCache()
            service.windows
        }
    }

    @Test
    fun `api 33 clears the cache before reading windows of another display`() {
        WindowSnapshotter(sdkInt = 33).snapshotDisplayWindows(service, 7)

        verifyOrder {
            service.clearCache()
            service.windowsOnAllDisplays
        }
    }

    @Test
    fun `older systems rewrite the unchanged service info instead`() {
        WindowSnapshotter(sdkInt = 32).snapshotWindows(service)

        verifyOrder {
            service.serviceInfo = info
            service.windows
        }
        verify(exactly = 0) { service.clearCache() }
    }

    @Test
    fun `a disconnected service has no info to rewrite`() {
        every { service.serviceInfo } returns null

        WindowSnapshotter(sdkInt = 32).snapshotWindows(service)

        verify(exactly = 0) { service.serviceInfo = any() }
    }
}
