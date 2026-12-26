package dev.aiauto.android.accessibility

/**
 * 功能用途：实现 AiAutomationAccessibilityService 对应的无障碍观察、截图、动作或用户触摸安全控制。
 */

import android.accessibilityservice.AccessibilityService
import android.content.SharedPreferences
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.accessibility.AccessibilityEvent

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

import dev.aiauto.android.accessibility.action.AccessibilityActionRouter
import dev.aiauto.android.accessibility.model.AccessibilityCommand
import dev.aiauto.android.accessibility.model.AccessibilityErrorCode
import dev.aiauto.android.accessibility.model.AccessibilityResult
import dev.aiauto.android.accessibility.model.AccessibilityScreenshot
import dev.aiauto.android.accessibility.model.ActionExecution
import dev.aiauto.android.accessibility.model.UiNodeSnapshot
import dev.aiauto.android.accessibility.model.UiWindowSnapshot
import dev.aiauto.android.accessibility.selector.SelectorMatcher
import dev.aiauto.android.accessibility.settings.AccessibilitySettingsRepository
import dev.aiauto.android.accessibility.snapshot.AccessibilitySnapshotter
import dev.aiauto.android.accessibility.snapshot.recycleSafely
import dev.aiauto.android.automation.recording.RecordingRuntime
import dev.aiauto.android.automation.recording.RecordingWindowTracker
import dev.aiauto.android.automation.recording.legacyRecordingDisplay
import dev.aiauto.android.automation.session.AutomationSessionRuntime

class AiAutomationAccessibilityService :
    AccessibilityService(),
    SharedPreferences.OnSharedPreferenceChangeListener {
    private lateinit var settingsRepository: AccessibilitySettingsRepository
    private lateinit var backend: AndroidAccessibilityBackend
    private lateinit var actionRouter: AccessibilityActionRouter
    private lateinit var replayRouter: AccessibilityActionRouter
    private lateinit var screenshotExecutor: ExecutorService
    private lateinit var userTouchMonitor: UserTouchMonitor

    // 录制期间单独占一个后台线程读窗口，避免阻塞事件送达。未录制时没有任务。
    private val recordingExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "recording-windows").apply { isDaemon = true }
    }
    private val recordingWindows = RecordingWindowTracker(
        capture = { displayId ->
            (backend.displayWindowSnapshots(displayId) as? AccessibilityResult.Success)?.value.orEmpty()
        },
        schedule = { delayMs, task ->
            // 服务销毁后线程池会拒绝任务，此时录制已经停止。
            runCatching { recordingExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS) }
        },
    )

    private val recordingObserver: (Int?) -> Unit = { displayId ->
        if (displayId == null) recordingWindows.stop() else recordingWindows.start(displayId)
        applyTargetPackages(recording = displayId != null)
    }

    /**
     * Toast 与通知的捕获缓冲。
     *
     * 在字段声明处初始化而不是 onServiceConnected：事件可能在服务完成其余
     * 初始化之前就到达，那时若字段未初始化会抛 UninitializedPropertyAccess。
     */
    private val transientMessages = TransientMessageCapture()

    override fun onServiceConnected() {
        super.onServiceConnected()
        settingsRepository = AccessibilitySettingsRepository.from(this)
        userTouchMonitor = UserTouchMonitor(
            notifyUserTouch = AutomationSessionRuntime::notifyUserTouch,
            currentSessionId = AutomationSessionRuntime::activeSessionId,
        )
        backend = AndroidAccessibilityBackend(
            service = this,
            settingsRepository = settingsRepository,
            snapshotter = AccessibilitySnapshotter(),
            userTouchMonitor = userTouchMonitor,
        )
        actionRouter = AccessibilityActionRouter(
            backend = backend,
            selectorMatcher = SelectorMatcher(),
        )
        replayRouter = AccessibilityActionRouter(backend, SelectorMatcher(), singleTap = true)
        screenshotExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "accessibility-screenshot").apply {
                isDaemon = true
            }
        }
        settingsRepository.registerListener(this)
        // 注册时会立即回调一次，由回调完成首次订阅配置。
        RecordingRuntime.observe(recordingObserver)
        AccessibilityRuntime.attach(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) {
            return
        }
        userTouchMonitor.onAccessibilityEvent(event)
        // Toast 与通知必须在事件到达的这一刻记录：Toast 只显示 2 到 3.5 秒，
        // 等调用方想查时它已经消失，事后查快照拿不到。
        transientMessages.onAccessibilityEvent(event)
        if (!RecordingRuntime.isListening()) {
            return
        }
        // 保持原触摸归因和通知捕获顺序。多屏时来源不明的事件不能猜为主屏。
        val displayId = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            event.displayId.takeIf { it >= 0 }
        } else {
            legacyRecordingDisplay(event.windowId) ?: recordingWindows.displayOf(event.windowId)
        } ?: return
        if (!RecordingRuntime.isListeningOn(displayId)) return
        recordingWindows.onEvent(event)
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val source = event.source?.let { node ->
            try {
                (AccessibilitySnapshotter().snapshot(node) as? AccessibilityResult.Success)?.value
            } finally {
                node.recycleSafely()
            }
        }
        // 点击关掉了自己的窗口时来源已失效，改用点击之前的语义树核对。
        RecordingRuntime.publish(event, source ?: recordingWindows.locate(event), displayId)
    }

    override fun onInterrupt() = Unit

    override fun onSharedPreferenceChanged(
        sharedPreferences: SharedPreferences?,
        key: String?,
    ) {
        applyTargetPackages()
    }

    override fun onDestroy() {
        AccessibilityRuntime.detach(this)
        RecordingRuntime.stopObserving(recordingObserver)
        recordingWindows.stop()
        recordingExecutor.shutdownNow()
        if (::settingsRepository.isInitialized) {
            settingsRepository.unregisterListener(this)
        }
        if (::screenshotExecutor.isInitialized) {
            screenshotExecutor.shutdownNow()
        }
        if (::userTouchMonitor.isInitialized) {
            userTouchMonitor.clearAutomationActions()
        }
        super.onDestroy()
    }

    internal fun snapshot(
        expectedPackage: String? = null,
    ): AccessibilityResult<UiNodeSnapshot> {
        when (val validation = backend.validateTarget(expectedPackage)) {
            is AccessibilityResult.Failure -> return validation
            is AccessibilityResult.Success -> Unit
        }
        return when (val opened = backend.openNodeSession(expectedPackage)) {
            is AccessibilityResult.Failure -> opened
            is AccessibilityResult.Success -> opened.value.use { session ->
                AccessibilityResult.Success(session.rootSnapshot)
            }
        }
    }

    internal fun execute(
        command: AccessibilityCommand,
        expectedPackage: String? = null,
    ): AccessibilityResult<ActionExecution> {
        if (expectedPackage != null) {
            when (val validation = backend.validateTarget(expectedPackage)) {
                is AccessibilityResult.Failure -> return validation
                is AccessibilityResult.Success -> Unit
            }
        }
        return actionRouter.execute(command)
    }

    /** 默认回放仍作用于活动窗口，但一次调用最多派发一次点按。 */
    internal fun executeReplay(command: AccessibilityCommand): AccessibilityResult<ActionExecution> =
        replayRouter.execute(command)

    /** 每次显式请求独占不可变的目标，避免并发请求和本地回放互相改变显示。 */
    internal fun executeOnDisplay(
        command: AccessibilityCommand,
        displayId: Int,
    ): AccessibilityResult<ActionExecution> {
        val scopedBackend = AndroidAccessibilityBackend(
            service = this,
            settingsRepository = settingsRepository,
            snapshotter = AccessibilitySnapshotter(),
            userTouchMonitor = userTouchMonitor,
            displayId = displayId,
        )
        return AccessibilityActionRouter(scopedBackend, SelectorMatcher()).execute(command)
    }

    /**
     * 枚举当前可见窗口的快照，按 z 序从上到下。
     *
     * 与 snapshot() 只回活动窗口单根不同：对话框、输入法候选栏、分屏对端与
     * 画中画在多数场景下都不是活动窗口，只看单根时这些界面上的节点根本不在
     * 候选集合里。窗口数量由 WindowSnapshotter 有界限制（上限 12），
     * 不会因异常设备上的窗口膨胀而失控。
     */
    internal fun windowSnapshots(
        expectedPackage: String? = null,
    ): AccessibilityResult<List<UiWindowSnapshot>> {
        when (val validation = backend.validateTarget(expectedPackage)) {
            is AccessibilityResult.Failure -> return validation
            is AccessibilityResult.Success -> Unit
        }
        return when (val opened = backend.openNodeSession(expectedPackage)) {
            is AccessibilityResult.Failure -> opened
            is AccessibilityResult.Success -> opened.value.use { session ->
                AccessibilityResult.Success(session.windows)
            }
        }
    }

    /**
     * 指定显示上白名单窗口的快照，供虚拟屏语义快照使用。
     *
     * 凭据锁定时一律拒绝，包括操作员允许锁屏运行的虚拟屏：保持「锁屏即暂停」的既有边界，
     * 锁屏挂机只用取帧与坐标输入。
     */
    internal fun displayWindowSnapshots(displayId: Int): AccessibilityResult<List<UiWindowSnapshot>> =
        backend.displayWindowSnapshots(displayId)

    internal fun hasPendingAction(): Boolean = userTouchMonitor.hasPendingAction()

    /** 屏存在但窗口暂缺可以等。取同屏最上层白名单窗口判断前台包，不能按预期包穿透新窗口。 */
    internal fun snapshotOnDisplay(displayId: Int): AccessibilityResult<UiNodeSnapshot> {
        val manager = getSystemService(DisplayManager::class.java)
        fun gone() = AccessibilityResult.Failure(
            AccessibilityErrorCode.DISPLAY_NOT_FOUND, "The replay display is no longer available",
        )
        if (manager?.getDisplay(displayId)?.isValid != true) return gone()
        val windows = displayWindowSnapshots(displayId)
        if (manager.getDisplay(displayId)?.isValid != true) return gone()
        return when (windows) {
            is AccessibilityResult.Failure -> windows
            is AccessibilityResult.Success -> AccessibilityResult.Success(windows.value.first().root)
        }
    }

    /** 在指定显示的焦点输入框光标处插入文本；披露与目标包未就绪时拒绝。 */
    internal fun insertText(displayId: Int, text: String): AccessibilityResult<TextInsertion> =
        when (val ready = backend.targetPackagesIfReady()) {
            is AccessibilityResult.Failure -> ready
            is AccessibilityResult.Success -> DisplayTextInserter(this).insert(displayId, text, ready.value)
        }

    internal suspend fun captureScreenshot(
        expectedPackage: String,
        displayId: Int = 0,
    ): AccessibilityResult<AccessibilityScreenshot> {
        // 一次截取独占同一编号，包括异步回调中的授权、目标包与敏感节点复核。
        val controller = AccessibilityScreenshotController(
            platform = AndroidScreenshotPlatform(this, screenshotExecutor, displayId),
            snapshot = { if (displayId == 0) snapshot(it) else snapshotOnDisplay(displayId) },
            acquireAuthorization = { AutomationSessionRuntime.acquireScreenshotAuthorization(it, displayId) },
            isAuthorizationActive = AutomationSessionRuntime::isScreenshotAuthorizationActive,
        )
        return controller.capture(expectedPackage)
    }

    private fun applyTargetPackages(recording: Boolean = RecordingRuntime.isListening()) {
        val settings = settingsRepository.load()
        val packages = if (settings.isReady) {
            settings.targetPackages.toTypedArray()
        } else {
            // A null or empty package list means every package to AccessibilityServiceInfo.
            arrayOf(packageName)
        }
        val currentServiceInfo = serviceInfo
        val touchConfiguration = userTouchMonitor.configuration(
            eventTypes = currentServiceInfo.eventTypes,
            flags = currentServiceInfo.flags,
            motionEventSources = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                currentServiceInfo.motionEventSources
            } else {
                0
            },
        )
        serviceInfo = currentServiceInfo.apply {
            packageNames = packages
            // configuration 以按位或的方式叠加事件类型，因此 manifest 里声明的
            // typeNotificationStateChanged 会被保留——Toast 捕获依赖它。
            // 若改成直接赋值就会静默丢掉该事件类型。
            // 内容变化事件量大，只在录制时订阅，用来判断保留的语义树是否过期。
            eventTypes = if (recording) {
                touchConfiguration.eventTypes or AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            } else {
                touchConfiguration.eventTypes and AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED.inv()
            }
            flags = touchConfiguration.flags
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                motionEventSources = touchConfiguration.motionEventSources
            }
        }
    }

    /**
     * 返回已捕获的 Toast 与通知文本。
     *
     * 只在目标包配置就绪时返回内容：未就绪时缓冲里可能有配置前捕获到的
     * 任意应用提示，那超出了用户授权的观察范围。
     */
    internal fun transientMessages(toastsOnly: Boolean): AccessibilityResult<List<TransientMessage>> {
        val settings = settingsRepository.load()
        if (!settings.isReady) {
            return AccessibilityResult.Failure(
                code = AccessibilityErrorCode.TARGET_PACKAGES_NOT_CONFIGURED,
                message = "Transient message capture requires configured target packages",
            )
        }
        val captured = if (toastsOnly) {
            transientMessages.toasts()
        } else {
            transientMessages.messages()
        }
        // 只回目标包的提示：Toast 事件的 packageName 是发出它的应用，
        // 回全部会把无关后台应用的通知泄露给调用方。
        return AccessibilityResult.Success(
            captured.filter { message ->
                message.packageName == null || message.packageName in settings.targetPackages
            },
        )
    }

    /** 清空提示缓冲，供调用方在一次操作前隔离历史提示。 */
    internal fun clearTransientMessages() {
        transientMessages.clear()
    }

    private fun activePackageName(): String? {
        val root = rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycleSafely()
        }
    }
}

object AccessibilityRuntime {
    @Volatile
    private var service: AiAutomationAccessibilityService? = null

    fun isAvailable(): Boolean = service != null

    fun snapshot(expectedPackage: String? = null): AccessibilityResult<UiNodeSnapshot> =
        service?.snapshot(expectedPackage) ?: serviceDisabled()

    /** 整次定屏回放的观察均通过同一服务取得，服务失效直接停止。 */
    fun snapshotOnDisplay(displayId: Int): AccessibilityResult<UiNodeSnapshot> =
        service?.snapshotOnDisplay(displayId) ?: serviceDisabled()

    /** 仅用于动作前等待，实际提交仍由原触摸监视器裁决。 */
    internal fun hasPendingAction(): Boolean = service?.hasPendingAction() == true

    fun execute(
        command: AccessibilityCommand,
        expectedPackage: String? = null,
    ): AccessibilityResult<ActionExecution> =
        service?.execute(command, expectedPackage) ?: serviceDisabled()

    /** 默认回放专用入口，不在手势失败后换坐标补点。 */
    fun executeReplay(command: AccessibilityCommand): AccessibilityResult<ActionExecution> =
        service?.executeReplay(command) ?: serviceDisabled()

    /** 指定显示的请求不能降级到默认执行器。 */
    fun executeOnDisplay(
        command: AccessibilityCommand,
        displayId: Int,
    ): AccessibilityResult<ActionExecution> =
        service?.executeOnDisplay(command, displayId) ?: serviceDisabled()

    /** 枚举当前可见窗口的快照，用于定位弹窗、输入法、分屏与画中画里的节点。 */
    fun windowSnapshots(
        expectedPackage: String? = null,
    ): AccessibilityResult<List<UiWindowSnapshot>> =
        service?.windowSnapshots(expectedPackage) ?: serviceDisabled()

    /** 指定显示上白名单窗口的快照，凭据锁定时拒绝。 */
    fun displayWindowSnapshots(displayId: Int): AccessibilityResult<List<UiWindowSnapshot>> =
        service?.displayWindowSnapshots(displayId) ?: serviceDisabled()

    /** 在指定显示的焦点输入框光标处插入文本，读不到原文时整框替换。 */
    fun insertText(displayId: Int, text: String): AccessibilityResult<TextInsertion> =
        service?.insertText(displayId, text) ?: serviceDisabled()

    suspend fun captureScreenshot(
        expectedPackage: String,
    ): AccessibilityResult<AccessibilityScreenshot> =
        service?.captureScreenshot(expectedPackage) ?: serviceDisabled()

    internal suspend fun captureScreenshotOnDisplay(
        expectedPackage: String,
        displayId: Int,
    ): AccessibilityResult<AccessibilityScreenshot> {
        require(displayId > 0)
        return service?.captureScreenshot(expectedPackage, displayId) ?: serviceDisabled()
    }

    /** 读取已捕获的 Toast 与通知文本。 */
    fun transientMessages(
        toastsOnly: Boolean = false,
    ): AccessibilityResult<List<TransientMessage>> =
        service?.transientMessages(toastsOnly) ?: serviceDisabled()

    /** 清空提示缓冲。 */
    fun clearTransientMessages(): Boolean {
        val active = service ?: return false
        active.clearTransientMessages()
        return true
    }

    internal fun attach(accessibilityService: AiAutomationAccessibilityService) {
        service = accessibilityService
    }

    internal fun detach(accessibilityService: AiAutomationAccessibilityService) {
        if (service === accessibilityService) {
            service = null
        }
    }

    private fun serviceDisabled(): AccessibilityResult.Failure =
        AccessibilityResult.Failure(
            code = AccessibilityErrorCode.SERVICE_DISABLED,
            message = "The accessibility service is not enabled",
            retryable = true,
        )
}
