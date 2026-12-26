package dev.aiauto.android.displayhost

/**
 * 功能用途：把 Shizuku 的安装、运行、版本、身份与授权情况归并成界面要展示的一个状态。
 */

/** 从上到下依次是启动 helper 的前提；第一个不满足的就是当前状态。 */
enum class ShizukuAvailability {
    UNSUPPORTED_ANDROID,
    NOT_INSTALLED,
    NOT_RUNNING,
    OUTDATED,
    ROOT_IDENTITY,
    NEEDS_PERMISSION,
    PERMISSION_BLOCKED,
    READY,
}

/** 一次探测的原始事实；binder 不可用时其余字段没有意义。 */
data class ShizukuFacts(
    val apiLevel: Int,
    val managerInstalled: Boolean,
    val binderAlive: Boolean,
    val version: Int = 0,
    val uid: Int = -1,
    val granted: Boolean = false,
    val permissionBlocked: Boolean = false,
)

object ShizukuRules {
    /** 用户服务从 Shizuku 协议版本 10 开始提供。 */
    const val MIN_VERSION = 10

    fun availability(facts: ShizukuFacts): ShizukuAvailability = when {
        facts.apiLevel < 33 -> ShizukuAvailability.UNSUPPORTED_ANDROID
        // 用 binder 判断是否可用；Sui 没有管理器应用，binder 存活时不要求已安装。
        !facts.binderAlive && !facts.managerInstalled -> ShizukuAvailability.NOT_INSTALLED
        !facts.binderAlive -> ShizukuAvailability.NOT_RUNNING
        facts.version < MIN_VERSION -> ShizukuAvailability.OUTDATED
        facts.uid != DisplaydHost.SHELL_UID -> ShizukuAvailability.ROOT_IDENTITY
        facts.granted -> ShizukuAvailability.READY
        facts.permissionBlocked -> ShizukuAvailability.PERMISSION_BLOCKED
        else -> ShizukuAvailability.NEEDS_PERMISSION
    }
}
