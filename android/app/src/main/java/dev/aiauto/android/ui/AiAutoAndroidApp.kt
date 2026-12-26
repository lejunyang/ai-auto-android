package dev.aiauto.android.ui

/**
 * 功能用途：组织 C 端四 tab 导航（助理、技能、记录、我的）与子页面路由，
 * 统一管理 Provider、无障碍、桌面桥、录制脚本存储等共享依赖的注入。
 */

import android.net.Uri
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument

import dev.aiauto.android.accessibility.settings.AccessibilityServiceStatus
import dev.aiauto.android.accessibility.settings.AccessibilitySettingsRepository
import dev.aiauto.android.automation.recording.RecordingScriptStore
import dev.aiauto.android.automation.session.history.SessionHistoryStore
import dev.aiauto.android.automation.session.AndroidAutomationSessionFactory
import dev.aiauto.android.bridge.DesktopBridgeController
import dev.aiauto.android.provider.ProviderConfigRepository
import dev.aiauto.android.ui.accessibility.AccessibilityScreen
import dev.aiauto.android.ui.bridge.DesktopBridgeScreen
import dev.aiauto.android.ui.bridge.lan.LanPairingViewModel
import dev.aiauto.android.ui.components.AppBottomNavigation
import dev.aiauto.android.ui.components.AppTab
import dev.aiauto.android.ui.components.clearFocusOnTapOutside
import dev.aiauto.android.ui.displayhost.DisplayHostScreen
import dev.aiauto.android.ui.displayhost.DisplayHostViewModel
import dev.aiauto.android.ui.history.HistoryScreen
import dev.aiauto.android.ui.home.AssistantScreen
import dev.aiauto.android.ui.provider.ProviderScreen
import dev.aiauto.android.ui.recording.RecordingHost
import dev.aiauto.android.ui.recording.RecordingViewModel
import dev.aiauto.android.ui.session.SessionScreen
import dev.aiauto.android.ui.session.SessionViewModel
import dev.aiauto.android.ui.navigation.switchTab
import dev.aiauto.android.ui.settings.SettingsScreen

/** 路由常量：四个主 tab 为根路由，其余为全屏子页面。 */
private object Route {
    const val ASSISTANT = "assistant"
    const val SKILLS = "skills"
    const val HISTORY = "history"
    const val SETTINGS = "settings"
    const val SESSION = "session?task={task}&displayId={displayId}"
    const val RECORDING = "recording?scriptId={scriptId}&startRecording={startRecording}"
    const val PROVIDER = "provider"
    const val ACCESSIBILITY = "accessibility"
    const val BRIDGE = "bridge"
    const val DISPLAY_HOST = "display-host"

    /**
     * 构造会话路由。任务文本必须 Uri.encode，避免含 &/#/?/中文等字符时
     * 破坏 query 解析；NavType.StringType 在回读时自动 decode，因此只需单次编码，
     * 不会双重编码。
     */
    fun session(task: String, displayId: Int): String =
        "session?task=${Uri.encode(task)}" + if (displayId == 0) "" else "&displayId=$displayId"

    /**
     * 构造录制路由。scriptId 为 UUID 但仍统一编码以防御异常输入；
     * startRecording 为布尔字面量无需编码。
     */
    fun recording(
        scriptId: String? = null,
        startRecording: Boolean = false,
    ): String =
        "recording?scriptId=${Uri.encode(scriptId ?: "")}&startRecording=$startRecording"
}

/** 底部导航可见的根路由集合。 */
private val TAB_ROUTES = setOf(
    Route.ASSISTANT,
    Route.SKILLS,
    Route.HISTORY,
    Route.SETTINGS,
)

@Composable
fun AiAutoAndroidApp(
    providerRepository: ProviderConfigRepository,
    accessibilityRepository: AccessibilitySettingsRepository,
    bridgeController: DesktopBridgeController,
) {
    val navController = rememberNavController()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // 共享只读状态：Provider 是否已配置、无障碍是否已配置并启用。
    val initialProvider = remember(providerRepository) { providerRepository.load() }
    val initialAccessibility = remember(accessibilityRepository) {
        accessibilityRepository.load()
    }
    var providerReady by remember { mutableStateOf(initialProvider.isConfigured) }
    var accessibilityConfigured by remember {
        mutableStateOf(initialAccessibility.isReady)
    }
    var accessibilityEnabled by remember {
        mutableStateOf(AccessibilityServiceStatus.isEnabled(context))
    }
    // targetPackages 必须响应式更新：用户在无障碍页修改目标应用后，
    // onSettingsChanged 与 ON_RESUME 都会重新读取，避免助理页/我的页显示陈旧范围。
    var targetPackages by remember {
        mutableStateOf(initialAccessibility.targetPackages)
    }

    // 会话工厂与录制脚本存储在导航层共享，避免每个页面重复创建。
    val sessionFactory = remember(
        context,
        providerRepository,
        accessibilityRepository,
    ) {
        AndroidAutomationSessionFactory(
            context = context,
            providerRepository = providerRepository,
            accessibilityRepository = accessibilityRepository,
        )
    }
    val recordingScriptStore = remember(context) {
        RecordingScriptStore.from(context)
    }
    // 会话历史存储：append-only、有界、损坏文件明确反馈，用于记录页真实运行历史。
    val sessionHistoryStore = remember(context) {
        SessionHistoryStore.from(context)
    }

    val bridgeState by bridgeController.state.collectAsStateWithLifecycle()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val showBottomBar = currentRoute in TAB_ROUTES

    // 页面恢复时重新读取无障碍与 Provider 状态，确保从系统设置/配置页返回后状态同步。
    DisposableEffect(lifecycleOwner, accessibilityRepository, providerRepository) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val latest = accessibilityRepository.load()
                accessibilityConfigured = latest.isReady
                accessibilityEnabled = AccessibilityServiceStatus.isEnabled(context)
                targetPackages = latest.targetPackages
                providerReady = providerRepository.load().isConfigured
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    androidx.compose.material3.Scaffold(
        bottomBar = {
            if (showBottomBar) {
                AppBottomNavigation(
                    currentRoute = currentRoute,
                    onTabSelected = { tab ->
                        // 统一走 switchTab，与页内跳 tab 使用完全相同的 NavOptions，
                        // 避免存档 key 被污染导致 tab 失效。
                        navController.switchTab(tab.route, Route.ASSISTANT)
                    },
                )
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Route.ASSISTANT,
            modifier = Modifier.padding(padding).clearFocusOnTapOutside(),
        ) {
            // 助理：任务输入、常用技能、最近活动、就绪状态。
            composable(Route.ASSISTANT) {
                AssistantScreen(
                    providerReady = providerReady,
                    accessibilityConfigured = accessibilityConfigured,
                    accessibilityEnabled = accessibilityEnabled,
                    targetPackages = targetPackages,
                    scriptStore = recordingScriptStore,
                    onStartTask = { task, displayId ->
                        navController.navigate(Route.session(task, displayId))
                    },
                    onOpenSkill = { scriptId ->
                        navController.navigate(Route.recording(scriptId = scriptId))
                    },
                    onStartRecording = {
                        navController.navigate(Route.recording(startRecording = true))
                    },
                    onGoToSkills = {
                        // 页内跳 tab 必须走 switchTab，不能裸 navigate（否则污染返回栈存档）。
                        navController.switchTab(AppTab.SKILLS.route, Route.ASSISTANT)
                    },
                    onGoToSettings = {
                        navController.switchTab(AppTab.SETTINGS.route, Route.ASSISTANT)
                    },
                )
            }

            // 技能：脚本列表、筛选、录制入口。
            composable(Route.SKILLS) {
                dev.aiauto.android.ui.skills.SkillsScreen(
                    scriptStore = recordingScriptStore,
                    onOpenSkill = { scriptId ->
                        navController.navigate(Route.recording(scriptId = scriptId))
                    },
                    onStartRecording = {
                        navController.navigate(Route.recording(startRecording = true))
                    },
                )
            }

            // 记录：真实会话运行历史，基于 phase 筛选，空态明确。
            composable(Route.HISTORY) {
                HistoryScreen(
                    historyStore = sessionHistoryStore,
                )
            }

            // 我的：状态汇总与设置入口。
            composable(Route.SETTINGS) {
                val context = LocalContext.current
                SettingsScreen(
                    providerReady = providerReady,
                    accessibilityConfigured = accessibilityConfigured,
                    accessibilityEnabled = accessibilityEnabled,
                    bridgeState = bridgeState,
                    targetPackages = targetPackages,
                    onProviderClick = { navController.navigate(Route.PROVIDER) },
                    onAccessibilityClick = { navController.navigate(Route.ACCESSIBILITY) },
                    onBridgeClick = { navController.navigate(Route.BRIDGE) },
                    onDisplayHostClick = { navController.navigate(Route.DISPLAY_HOST) },
                    // 悬浮入口：引导至系统设置授予 SYSTEM_ALERT_WINDOW 权限。
                    onOverlayClick = {
                        val intent = android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.fromParts("package", context.packageName, null),
                        )
                        context.startActivity(intent)
                    },
                )
            }

            // 会话详情：真实 AI 任务执行状态机。
            composable(
                route = Route.SESSION,
                arguments = listOf(
                    navArgument("task") {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                    navArgument("displayId") {
                        type = NavType.IntType
                        defaultValue = 0
                    },
                ),
            ) { backStackEntry ->
                val initialTask = backStackEntry.arguments?.getString("task").orEmpty()
                // SessionRuntime 由 AiAutoApplication.onCreate 初始化，此处不重复初始化。
                val sessionViewModel: SessionViewModel = viewModel(
                    factory = SessionViewModel.factory(
                        appContext = LocalContext.current.applicationContext,
                        availablePackages = sessionFactory.configuredTargetPackages().sorted(),
                        displayId = requireNotNull(backStackEntry.arguments).getInt("displayId"),
                    ),
                )
                SessionScreen(
                    viewModel = sessionViewModel,
                    initialTask = initialTask,
                    onBack = navController::popBackStack,
                )
            }

            // 录制流程：复用现有 RecordingHost，支持从技能页直接进入详情或新建录制。
            composable(
                route = Route.RECORDING,
                arguments = listOf(
                    navArgument("scriptId") {
                        type = NavType.StringType
                        defaultValue = ""
                    },
                    navArgument("startRecording") {
                        type = NavType.BoolType
                        defaultValue = false
                    },
                ),
            ) { backStackEntry ->
                val scriptId = backStackEntry.arguments?.getString("scriptId")
                    ?.takeIf(String::isNotBlank)
                val startRecording =
                    backStackEntry.arguments?.getBoolean("startRecording") == true
                val recordingViewModel: RecordingViewModel = viewModel(
                    factory = RecordingViewModel.factory(context),
                )
                RecordingHost(
                    viewModel = recordingViewModel,
                    onBack = navController::popBackStack,
                    initialScriptId = scriptId,
                    startRecordingImmediately = startRecording,
                )
            }

            // AI 模型配置（现有 ProviderScreen）。
            composable(Route.PROVIDER) {
                ProviderScreen(
                    repository = providerRepository,
                    onBack = navController::popBackStack,
                    onProviderStateChanged = { providerReady = it },
                )
            }

            // 应用与权限（现有 AccessibilityScreen）。
            composable(Route.ACCESSIBILITY) {
                AccessibilityScreen(
                    repository = accessibilityRepository,
                    serviceEnabled = accessibilityEnabled,
                    onBack = navController::popBackStack,
                    onSettingsChanged = {
                        accessibilityConfigured = it.isReady
                        targetPackages = it.targetPackages
                    },
                )
            }

            // 连接电脑：LAN 配对以底部弹窗承接，不再单独导航全屏页。
            composable(Route.BRIDGE) {
                val pairingViewModel: LanPairingViewModel = viewModel(
                    factory = LanPairingViewModel.factory(context),
                )
                DesktopBridgeScreen(
                    controller = bridgeController,
                    pairingViewModel = pairingViewModel,
                    onBack = navController::popBackStack,
                )
            }

            // 虚拟屏服务：经 Shizuku 在手机上启动 helper，离开页面即断开 Shizuku 服务。
            composable(Route.DISPLAY_HOST) {
                DisplayHostScreen(
                    viewModel = viewModel(factory = DisplayHostViewModel.factory(context)),
                    onBack = navController::popBackStack,
                )
            }
        }
    }
}
