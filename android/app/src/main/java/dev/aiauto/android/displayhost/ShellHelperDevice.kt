package dev.aiauto.android.displayhost

/**
 * 功能用途：在 Shizuku 的 shell 进程里实现 displayd 所需的固定文件、进程与套接字操作。
 */

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

internal class ShellHelperDevice(private val bundled: () -> InputStream) : HelperDevice {
    override val uid: Int get() = Process.myUid()
    override val apiLevel: Int get() = Build.VERSION.SDK_INT
    private val digest by lazy { bundled().use(::sha256) }

    override fun request(method: String): HelperReply? {
        val socket = LocalSocket()
        socket.use {
            try {
                it.connect(LocalSocketAddress(DisplaydHost.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            } catch (_: IOException) {
                return null
            }
            it.soTimeout = TIMEOUT_MS
            // 先核对对端再发送任何内容；进程名从 /proc 读取，与 uid 一起由系统保证。
            val peer = it.peerCredentials
            val name = runCatching {
                File("/proc/${peer.pid}/cmdline").readText().substringBefore('\u0000')
            }.getOrDefault("")
            if (peer.uid != DisplaydHost.SHELL_UID || name != DisplaydHost.PROCESS_NAME) {
                return HelperReply(peer.uid, peer.pid, name, "")
            }
            it.outputStream.write("{\"id\":1,\"method\":\"$method\"}\n".toByteArray())
            it.outputStream.flush()
            return HelperReply(peer.uid, peer.pid, name, readLine(it.inputStream))
        }
    }

    override fun installedDigest(): String? = try {
        val descriptor = Os.open(DisplaydHost.HELPER_PATH, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        FileInputStream(descriptor).use(::sha256)
    } catch (_: ErrnoException) {
        null
    }

    override fun bundledDigest(): String = digest

    override fun install() {
        if (installedDigest() == digest) return
        // 先写到新建的临时文件并核对，再原子替换；失败不会留下写了一半的 helper。
        val temporary = File("${DisplaydHost.HELPER_PATH}.${Process.myPid()}.tmp")
        temporary.delete()
        try {
            val flags = OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW
            FileOutputStream(Os.open(temporary.path, flags, FILE_MODE)).use { output ->
                bundled().use { it.copyTo(output) }
                output.fd.sync()
            }
            check(FileInputStream(temporary).use(::sha256) == digest) { "helper 写入后摘要不一致" }
            Os.rename(temporary.path, DisplaydHost.HELPER_PATH)
        } finally {
            temporary.delete()
        }
    }

    override fun launch() {
        ProcessBuilder("/system/bin/sh", "-c", DisplaydHost.LAUNCH_COMMAND).start().waitFor()
    }

    override fun removeFiles() {
        File(DisplaydHost.HELPER_PATH).delete()
        File(DisplaydHost.LOG_PATH).delete()
    }

    override fun pause(milliseconds: Long) = Thread.sleep(milliseconds)

    private fun readLine(input: InputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val byte = input.read()
            if (byte < 0 || byte == '\n'.code) return line.toString(Charsets.UTF_8.name())
            if (line.size() >= MAX_LINE_BYTES) throw IOException("helper 响应过长")
            line.write(byte)
        }
    }

    private fun sha256(input: InputStream): String {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val TIMEOUT_MS = 5_000
        const val MAX_LINE_BYTES = 256 * 1024
        const val FILE_MODE = 420 // 八进制 0644，与 adb push 的结果一致
    }
}
