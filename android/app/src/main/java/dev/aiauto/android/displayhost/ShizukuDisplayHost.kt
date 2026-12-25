package dev.aiauto.android.displayhost

/**
 * 功能用途：App 侧的 Shizuku 适配，探测前提、请求授权，并在需要时连接用户服务。
 *
 * 授权框由 Shizuku 弹出并由用户决定；这里不代点，也不在后台自动启动 helper。
 */

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import dev.aiauto.android.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import rikka.shizuku.Shizuku

/** 界面逻辑依赖的端口，测试用假实现替换真实 Shizuku。 */
interface DisplayHostPort {
    fun facts(): ShizukuFacts

    /** 可用性可能变化时回调；关闭返回值即停止监听。 */
    fun observe(onChange: () -> Unit): AutoCloseable

    fun requestPermission()

    /** 连接用户服务并调用一次；连接失败或对方退出时抛出异常。 */
    suspend fun call(operation: (IDisplayHost) -> String): DisplayHostReport

    /** 断开并移除用户服务；已经启动的 helper 不受影响。 */
    fun release()
}

class ShizukuDisplayHost(context: Context) : DisplayHostPort {
    private val application = context.applicationContext
    private val arguments = Shizuku.UserServiceArgs(
        ComponentName(application.packageName, DisplayHostUserService::class.java.name),
    ).daemon(false).processNameSuffix("display-host").debuggable(BuildConfig.DEBUG).version(BuildConfig.VERSION_CODE)

    private var service: IDisplayHost? = null
    private var pending: CompletableDeferred<IDisplayHost>? = null
    private var bound = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val host = binder?.takeIf(IBinder::pingBinder)?.let(IDisplayHost.Stub::asInterface)
            synchronized(this@ShizukuDisplayHost) {
                service = host
                if (host != null) pending?.complete(host)
                else pending?.completeExceptionally(IllegalStateException("Shizuku 没有返回可用的服务"))
                pending = null
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            synchronized(this@ShizukuDisplayHost) {
                service = null
                bound = false
            }
        }
    }

    override fun facts(): ShizukuFacts {
        val alive = Shizuku.pingBinder()
        val installed = runCatching { application.packageManager.getPackageInfo(MANAGER_PACKAGE, 0) }.isSuccess
        if (!alive) return ShizukuFacts(Build.VERSION.SDK_INT, installed, binderAlive = false)
        return try {
            // 旧版 Shizuku 没有这里用到的授权接口，先看版本再继续读。
            if (Shizuku.isPreV11()) return ShizukuFacts(Build.VERSION.SDK_INT, installed, binderAlive = true)
            ShizukuFacts(
                apiLevel = Build.VERSION.SDK_INT,
                managerInstalled = installed,
                binderAlive = true,
                version = Shizuku.getVersion(),
                uid = Shizuku.getUid(),
                granted = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED,
                permissionBlocked = Shizuku.shouldShowRequestPermissionRationale(),
            )
        } catch (_: RuntimeException) {
            // 探测途中 Shizuku 退出，按未运行处理。
            ShizukuFacts(Build.VERSION.SDK_INT, installed, binderAlive = false)
        }
    }

    override fun observe(onChange: () -> Unit): AutoCloseable {
        val received = Shizuku.OnBinderReceivedListener { onChange() }
        val dead = Shizuku.OnBinderDeadListener { onChange() }
        val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> onChange() }
        Shizuku.addBinderReceivedListener(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        return AutoCloseable {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
            Shizuku.removeRequestPermissionResultListener(permission)
        }
    }

    override fun requestPermission() = Shizuku.requestPermission(PERMISSION_REQUEST)

    override suspend fun call(operation: (IDisplayHost) -> String): DisplayHostReport =
        withContext(Dispatchers.IO) { DisplayHostReport.decode(operation(connect())) }

    private suspend fun connect(): IDisplayHost {
        val waiting = synchronized(this) {
            service?.takeIf { it.asBinder().pingBinder() }?.let { return it }
            CompletableDeferred<IDisplayHost>().also { pending = it }
        }
        Shizuku.bindUserService(arguments, connection)
        synchronized(this) { bound = true }
        return try {
            withTimeout(BIND_TIMEOUT_MS) { waiting.await() }
        } catch (_: TimeoutCancellationException) {
            throw IllegalStateException("Shizuku 没有在 ${BIND_TIMEOUT_MS / 1000} 秒内启动服务")
        }
    }

    override fun release() {
        val connected = synchronized(this) { bound.also { bound = false; service = null } }
        if (connected) runCatching { Shizuku.unbindUserService(arguments, connection, true) }
    }

    companion object {
        const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"
        private const val PERMISSION_REQUEST = 60
        private const val BIND_TIMEOUT_MS = 10_000L
    }
}
