package com.anzhi.os.ui.dashboard

import com.anzhi.os.ui.components.TempCardData

/** 安知仪表盘统一状态 — 所有组件数据 + 全局控制状态。 */
data class DashboardState(
    // ── 基础信息 ──
    val time: String = "",
    val dayOfWeek: String = "",
    val date: String = "",
    val greetingOverride: String? = null,

    // ── 天气 ──
    val weather: WeatherData = WeatherData(),

    // ── 消息 ──
    val messages: List<MessageItem> = emptyList(),

    // ── 信息板（取件码 / 验证码） ──
    val infoBoard: List<InfoBoardEntry> = emptyList(),

    // ── 日历 ──
    val calendar: List<CalendarEvent> = emptyList(),

    // ── 待办 ──
    val todos: List<TodoItem> = emptyList(),

    // ── 数据源是否通过信 ──
    val messagesLoaded: Boolean = false,
    val calendarLoaded: Boolean = false,
    val todosLoaded: Boolean = false,

    // ── 临时卡片 ──
    val tempCard: TempCardData? = null,
    val tempCards: List<TempCardData> = emptyList(),

    // ── 状态 ──
    val batteryPercent: Int = 50,
    val batteryCharging: Boolean = false,
    val location: String = "",
    val wifiOn: Boolean = false,
    val dndOn: Boolean = false,
    val brightness: Int = 80,
    val volume: Int = 60,
    val bodyConnected: Boolean = false,
    val flashlightOn: Boolean = false,
    val autoRotateOn: Boolean = false,

    // ── 布局 ──
    val widgetOrder: List<String> = listOf(
        "greeting", "infoboard", "weather", "messages", "calendar", "todos", "tempcard"
    ),

    // ── 面板状态 ──
    val activePanel: ActivePanel = ActivePanel.NONE,

    // ── 锁屏桥接状态 ──
    val lockScreenMessage: String? = null
)

enum class ActivePanel {
    NONE, CONTROL, DRAWER, CHAT
}

// ── 子数据类 ──

data class WeatherData(
    val condition: String = "—",
    val temp: Int = 0,
    val high: Int = 0,
    val low: Int = 0,
    val icon: String = "",
    val available: Boolean = false
)

data class MessageItem(
    val id: String,
    val sender: String,
    val text: String,
    val time: Long,
    val isImportant: Boolean = false,
    val isAnzhiMessage: Boolean = false
)

data class CalendarEvent(
    val id: String,
    val title: String,
    val startTime: Long,
    val endTime: Long,
    val allDay: Boolean = false,
    val location: String = ""
)

/**
 * 信息板上的一条（取件码 / 验证码）。
 *
 * 验证码只活在手机本地 10 分钟，不进上行给 VPS 的那份上下文。
 */
data class InfoBoardEntry(
    val kind: String,
    val code: String,
    val keyword: String = "",
    val courier: String? = null,
    val station: String? = null,
    val note: String? = null,
    val minutesAgo: Long = 0L,
    val expiresInMin: Long = 0L
) {
    val isVerify: Boolean get() = kind == "verify"

    /** 卡片上那一行主文案。 */
    fun headline(): String = when {
        isVerify -> "验证码 $code"
        station != null -> "$station · $code"
        courier != null -> "$courier · $code"
        else -> "$keyword $code"
    }

    /** 副文案：还剩多久 / 什么时候到的 / 备注。 */
    fun subline(): String? {
        if (expiresInMin in 1..Long.MAX_VALUE) {
            return when {
                expiresInMin < 60 -> "还剩 $expiresInMin 分钟"
                else -> "还剩 ${expiresInMin / 60} 小时"
            }
        }
        note?.takeIf { it.isNotBlank() }?.let { return it }
        return if (minutesAgo >= 1) "${minutesAgo} 分钟前" else null
    }
}

data class TodoItem(
    val id: String,
    val text: String,
    val done: Boolean = false,
    val priority: String = "normal"
)
