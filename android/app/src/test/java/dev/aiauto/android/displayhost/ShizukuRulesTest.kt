package dev.aiauto.android.displayhost

/** 测试用途：验证 Shizuku 各前提按顺序归并成唯一状态，root 身份与旧版本不会被当成可用。 */

import org.junit.Assert.assertEquals
import org.junit.Test

class ShizukuRulesTest {
    private val ready = ShizukuFacts(35, managerInstalled = true, binderAlive = true, version = 13, uid = 2000, granted = true)

    @Test
    fun `each missing prerequisite has its own state`() {
        val cases = mapOf(
            ready to ShizukuAvailability.READY,
            ready.copy(apiLevel = 32) to ShizukuAvailability.UNSUPPORTED_ANDROID,
            ready.copy(managerInstalled = false, binderAlive = false) to ShizukuAvailability.NOT_INSTALLED,
            ready.copy(binderAlive = false) to ShizukuAvailability.NOT_RUNNING,
            ready.copy(version = 9) to ShizukuAvailability.OUTDATED,
            ready.copy(uid = 0) to ShizukuAvailability.ROOT_IDENTITY,
            ready.copy(managerInstalled = false, uid = 0) to ShizukuAvailability.ROOT_IDENTITY,
            ready.copy(granted = false) to ShizukuAvailability.NEEDS_PERMISSION,
            ready.copy(granted = false, permissionBlocked = true) to ShizukuAvailability.PERMISSION_BLOCKED,
        )
        for ((facts, expected) in cases) assertEquals(facts.toString(), expected, ShizukuRules.availability(facts))
    }
}
