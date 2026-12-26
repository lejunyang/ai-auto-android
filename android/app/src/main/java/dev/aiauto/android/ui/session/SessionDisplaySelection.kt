package dev.aiauto.android.ui.session

/** 功能用途：维护任务发起时可见的公共演示屏列表。屏幕失效后只接受用户主动重选。 */

import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext

// 公开 SDK 不能确认显示类型或创建方。与电脑建屏使用的公共演示属性匹配，仍可能列出外接屏。
internal fun DisplayManager?.sessionDisplayIds(): List<Int> =
    this?.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).orEmpty()
        .filter { it.displayId > 0 && it.isValid && it.flags and Display.FLAG_PRIVATE == 0 }
        .map { it.displayId }
        .sorted()

internal data class SessionDisplaySelection(
    val selectedId: Int = 0,
    val unavailable: Boolean = false,
    val secondaryIds: List<Int> = emptyList(),
) {
    // 移除通知可能先于旧按钮的点击到达，编号重用也不能悄悄恢复原选择。
    fun select(id: Int) = copy(selectedId = id, unavailable = id != 0 && id !in secondaryIds)

    fun refresh(ids: List<Int>, removedId: Int? = null) = copy(
        secondaryIds = ids,
        unavailable = unavailable || (selectedId != 0 && (selectedId !in ids || selectedId == removedId)),
    )
}

@Composable
internal fun rememberSessionDisplaySelection(): MutableState<SessionDisplaySelection> {
    val manager = LocalContext.current.getSystemService(DisplayManager::class.java)
    // 旋转或返回时只恢复用户选择，候选屏必须重新查询。
    val selection = rememberSaveable(
        stateSaver = listSaver<SessionDisplaySelection, Any>(
            save = { listOf(it.selectedId, it.unavailable) },
            restore = { SessionDisplaySelection(it[0] as Int, it[1] as Boolean) },
        ),
    ) { mutableStateOf(SessionDisplaySelection()) }
    DisposableEffect(manager) {
        fun refresh(removedId: Int? = null) {
            selection.value = selection.value.refresh(manager.sessionDisplayIds(), removedId)
        }
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = refresh()
            override fun onDisplayChanged(displayId: Int) = refresh()
            override fun onDisplayRemoved(displayId: Int) = refresh(displayId)
        }
        manager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        refresh()
        onDispose { manager?.unregisterDisplayListener(listener) }
    }
    return selection
}
