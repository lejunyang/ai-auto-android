package dev.aiauto.android.displayhost

/**
 * 功能用途：Shizuku 用户服务入口，在 shell 进程里承载 [DisplaydHost]。
 *
 * Shizuku 只把这个 Binder 交给本 App。它不登记为系统服务，也不进入 Bridge、MCP 或 AI 会话，
 * 因此远端和模型都无法触发启动或停止。
 */

import kotlin.system.exitProcess

class DisplayHostUserService : IDisplayHost.Stub() {
    private val host = DisplaydHost(
        // helper 从 App 自己的 APK 里读取，调用方无法替换成别的文件。
        ShellHelperDevice {
            checkNotNull(DisplayHostUserService::class.java.classLoader?.getResourceAsStream(HELPER_ASSET)) {
                "App 没有内置 helper"
            }
        },
    )

    override fun destroy() {
        exitProcess(0)
    }

    @Synchronized
    override fun status(): String = host.status().encode()

    @Synchronized
    override fun start(): String = host.start().encode()

    @Synchronized
    override fun stop(): String = host.stop().encode()

    private companion object {
        const val HELPER_ASSET = "assets/displayd/aactl-displayd.apk"
    }
}
