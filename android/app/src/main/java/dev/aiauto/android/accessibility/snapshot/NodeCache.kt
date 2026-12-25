package dev.aiauto.android.accessibility.snapshot

/**
 * 功能用途：在读取界面前丢弃无障碍框架的节点缓存，保证快照、选择器定位和文本插入看到的是当前界面。
 */

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.os.Build

/**
 * 清空本服务的节点与窗口缓存。
 *
 * 框架会缓存读过的节点，只靠界面变化事件失效；API 35 模拟器实测点按后 9 秒内仍读到旧文字，
 * 主屏与虚拟屏都如此。旧快照会让界面代号核对放行过期动作，所以每次读取前主动清空。
 *
 * API 33 起有公开的 clearCache()；更早版本没有，但重设服务信息时框架会一并清空缓存，
 * 这里把当前配置原样写回，不改变任何订阅范围。
 */
// sdkInt 由调用方传入以便单测覆盖两条分支，lint 识别不出这种版本判断。
@SuppressLint("NewApi")
internal fun AccessibilityService.dropNodeCache(sdkInt: Int = Build.VERSION.SDK_INT) {
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        clearCache()
    } else {
        serviceInfo?.let { serviceInfo = it }
    }
}
