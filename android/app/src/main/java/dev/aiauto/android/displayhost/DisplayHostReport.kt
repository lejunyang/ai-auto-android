package dev.aiauto.android.displayhost

/**
 * 功能用途：定义虚拟屏 helper 的状态报告，以及它在用户服务与 App 之间的 JSON 表达。
 */

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** helper 当前状态；FOREIGN 表示固定套接字被不认识的进程占用，既不连接也不停止它。 */
@Serializable
enum class HelperState { STOPPED, RUNNING, FOREIGN }

/**
 * 一次查询、启动或停止的结果。
 *
 * @param errorCode 为空表示本次操作成功；state 始终是操作之后的实际状态。
 * @param sameBuild 正在运行的 helper 是否与 App 内置的同一份；电脑端启动的其它版本为 false。
 * @param cameraMode 是否由电脑以摄像头模式启动。
 */
@Serializable
data class DisplayHostReport(
    val state: HelperState,
    val pid: Int = 0,
    val displays: Int = 0,
    val sameBuild: Boolean = true,
    val cameraMode: Boolean = false,
    val errorCode: String? = null,
    val message: String? = null,
) {
    fun encode(): String = json.encodeToString(this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun decode(text: String): DisplayHostReport = json.decodeFromString(text)
    }
}
