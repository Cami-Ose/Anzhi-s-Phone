package com.anzhi.os.wake

/* ---- 会话：状态恢复与时长计算（自 AnzhiWakeManager） ---- */

import com.anzhi.os.cdp.NEVER_CHATTED_MINUTES

private const val KEY_APP_SWITCH_COUNT = "app_switch_count"
private const val KEY_APP_SWITCH_WINDOW_START = "app_switch_window_start"
private const val KEY_SESSION_START_TIME = "session_start_time"
private const val KEY_LAST_APP = "last_app"
private const val KEY_LAST_CHAT_TIME = "last_chat_time"

/**
 * 从库里恢复上次的状态。
 *
 * 冷启动后内存全空，这几个值必须从盘上捡回来，否则连续使用检测和沉默判断都从零开始。
 */
internal data class WakeRestoredState(
    val appSwitchCount: Int,
    val appSwitchWindowStart: Long,
    val sessionStartTime: Long,
    val lastApp: String,
)

internal fun WakeDbHelper.restoreState(): WakeRestoredState = WakeRestoredState(
    appSwitchCount = get(KEY_APP_SWITCH_COUNT, "0").toIntOrNull() ?: 0,
    appSwitchWindowStart = get(KEY_APP_SWITCH_WINDOW_START, "0").toLongOrNull() ?: 0L,
    sessionStartTime = get(KEY_SESSION_START_TIME, "0").toLongOrNull() ?: 0L,
    lastApp = get(KEY_LAST_APP, ""),
)

/** 距上次聊天过了多少分钟。从没聊过返回 [NEVER_CHATTED_MINUTES]。 */
internal fun WakeDbHelper.computeMinutesSinceLastChat(): Long {
    val lastChatTime = get(KEY_LAST_CHAT_TIME, "0").toLongOrNull() ?: 0L
    if (lastChatTime == 0L) return NEVER_CHATTED_MINUTES
    return (System.currentTimeMillis() - lastChatTime) / 60_000L
}
