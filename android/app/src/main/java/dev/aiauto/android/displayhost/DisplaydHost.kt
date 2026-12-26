package dev.aiauto.android.displayhost

/**
 * 功能用途：在 shell 身份下查询、启动和停止 displayd，规则与电脑端 aactl display start/stop 一致。
 *
 * 安全边界：
 * - 只使用 App 内置的 helper、固定路径与固定启动命令，不接受调用方传入的任何内容。
 * - 连接后先核对对端 uid 与进程名，套接字被其它进程占用时不发送请求、不停止对方。
 * - 只在 shell（uid 2000）下工作；root 身份启动的 helper 电脑端不认，也没有必要放大权限。
 */

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 一次本地套接字问答；peerUid 与 processName 来自内核，不来自对方自报。 */
data class HelperReply(val peerUid: Int, val peerPid: Int, val processName: String, val line: String)

/** shell 进程能做的固定操作，便于用假实现测试流程。 */
interface HelperDevice {
    val uid: Int
    val apiLevel: Int

    /** 向固定套接字发一个无参数请求；没有监听者时返回 null。 */
    fun request(method: String): HelperReply?

    /** 固定路径上 helper 的 SHA-256；文件不存在返回 null。 */
    fun installedDigest(): String?

    /** App 内置 helper 的 SHA-256。 */
    fun bundledDigest(): String

    /** 把内置 helper 写到固定路径，写完核对摘要后才替换。 */
    fun install()

    /** 执行固定启动命令，不等待就绪。 */
    fun launch()

    fun removeFiles()
    fun pause(milliseconds: Long)
}

class DisplaydHost(private val device: HelperDevice) {

    fun status(): DisplayHostReport = guarded { inspect() }

    fun start(): DisplayHostReport = guarded {
        val current = inspect()
        if (current.state != HelperState.STOPPED) return@guarded current
        device.install()
        device.launch()
        repeat(START_POLLS) {
            device.pause(POLL_MS)
            val state = inspect()
            if (state.state != HelperState.STOPPED) return@guarded state
        }
        failure("START_FAILED", "helper 没有在 ${START_POLLS * POLL_MS / 1000} 秒内启动。")
    }

    fun stop(): DisplayHostReport = guarded {
        val current = inspect()
        if (current.state != HelperState.RUNNING) return@guarded current
        if (current.cameraMode) {
            // 摄像头模式的停止要先等应用释放相机，并清理电脑端建立的伴生关联，只能由电脑端完成。
            return@guarded current.copy(
                errorCode = "CAMERA_MODE",
                message = "这个 helper 由电脑以摄像头模式启动，请在电脑上运行 aactl display stop。",
            )
        }
        val reply = device.request("shutdown")
        if (reply != null) result(reply)
        repeat(STOP_POLLS) {
            device.pause(POLL_MS)
            if (inspect().state == HelperState.STOPPED) {
                device.removeFiles()
                return@guarded DisplayHostReport(HelperState.STOPPED)
            }
        }
        inspect().copy(errorCode = "STOP_TIMEOUT", message = "helper 仍在运行，没有强制结束它；请稍后重试。")
    }

    private fun inspect(): DisplayHostReport {
        val hello = device.request("hello") ?: return DisplayHostReport(HelperState.STOPPED)
        if (hello.peerUid != SHELL_UID || hello.processName != PROCESS_NAME) {
            return DisplayHostReport(
                state = HelperState.FOREIGN,
                errorCode = "IDENTITY_MISMATCH",
                message = "虚拟屏 helper 的固定套接字被其它进程占用，没有连接它。",
            )
        }
        val capabilities = result(hello)["capabilities"] as? JsonObject
        val displays = device.request("display.list")?.let { result(it)["displays"] as? JsonArray }
        return DisplayHostReport(
            state = HelperState.RUNNING,
            pid = hello.peerPid,
            displays = displays?.size ?: 0,
            sameBuild = device.installedDigest() == device.bundledDigest(),
            cameraMode = capabilities?.get("virtualCamera")?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    private fun result(reply: HelperReply): JsonObject {
        val message = Json.parseToJsonElement(reply.line).jsonObject
        if (message["ok"]?.jsonPrimitive?.booleanOrNull == true) {
            return message["result"] as? JsonObject ?: JsonObject(emptyMap())
        }
        val error = message["error"] as? JsonObject
        throw HelperRejected(
            error?.get("code")?.jsonPrimitive?.contentOrNull ?: "PROTOCOL_ERROR",
            error?.get("message")?.jsonPrimitive?.contentOrNull ?: "helper 返回了无法识别的内容。",
        )
    }

    /** 统一把前提不满足与执行失败变成报告；异常不跨进程传播，界面总能拿到原因。 */
    private fun guarded(block: () -> DisplayHostReport): DisplayHostReport {
        if (device.uid != SHELL_UID) {
            return failure("UNSUPPORTED_IDENTITY", "只支持以 shell 身份运行的 Shizuku。")
        }
        if (device.apiLevel < MIN_API) return failure("UNSUPPORTED_API", "虚拟屏需要 Android 13 或更高版本。")
        return try {
            block()
        } catch (rejected: HelperRejected) {
            val state = runCatching { inspect() }.getOrElse { DisplayHostReport(HelperState.RUNNING) }
            state.copy(errorCode = rejected.code, message = rejected.message)
        } catch (error: Exception) {
            failure("HOST_FAILED", "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(MAX_MESSAGE))
        }
    }

    private fun failure(code: String, message: String) =
        DisplayHostReport(HelperState.STOPPED, errorCode = code, message = message)

    private class HelperRejected(val code: String, message: String) : Exception(message)

    companion object {
        const val SHELL_UID = 2000
        const val PROCESS_NAME = "aactl-displayd"
        const val SOCKET_NAME = "aactl-displayd-v1"
        const val HELPER_PATH = "/data/local/tmp/aactl-displayd.apk"
        const val LOG_PATH = "/data/local/tmp/aactl-displayd.log"

        /** 与电脑端 StartDisplayd 逐字一致，两边启动的 helper 没有区别。 */
        const val LAUNCH_COMMAND =
            "CLASSPATH=$HELPER_PATH nohup app_process / --nice-name=$PROCESS_NAME " +
                "dev.aiauto.displayd.Main </dev/null >$LOG_PATH 2>&1 &"
        private const val MIN_API = 33
        private const val POLL_MS = 200L
        private const val START_POLLS = 40
        private const val STOP_POLLS = 40
        private const val MAX_MESSAGE = 300
    }
}
