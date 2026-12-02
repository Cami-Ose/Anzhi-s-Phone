package com.anzhi.os.cdp

import org.json.JSONArray
import org.json.JSONObject

/** 对话上下文快照——冻结注入时刻的全部状态。 */
data class ConversationSnapshot(
    /** 当前时间（显示用，如 "14:30 周三"） */
    val timeDisplay: String,

    val timestampMs: Long,

    val minutesSinceLastChat: Int,

    /** 位置：设计口径是小窝/教室/在外。 */
    val location: String,

    val cami: CamiState,

    val weather: WeatherInfo?,

    val upcomingCalendar: List<CalendarEntry>,

    val mood: MoodInfo?,

    val memoryHits: List<MemoryHit>,

    /** VPS 推送的其他上下文（自由格式 JSON，预留扩展） */
    val extra: JSONObject = JSONObject()
) {
    /** 序列化为给 Gemini CDP 注入的上下文 JSON。 */
    fun toInjectJson(): JSONObject = JSONObject().apply {
        put("time", timeWithSilence(timeDisplay, minutesSinceLastChat.toLong()))
        put("minutes_since_last_chat", minutesSinceLastChat)
        put("location", location)
        put("cami", JSONObject().apply {
            put("foreground_app", cami.foregroundApp)
            put("screen_on", cami.screenOn)
            put("battery", cami.battery)
        })
        if (weather != null) {
            put("weather", JSONObject().apply {
                put("condition", weather.condition)
                put("temp", weather.temp)
            })
        }
        if (upcomingCalendar.isNotEmpty()) {
            put("calendar", JSONArray().apply {
                upcomingCalendar.forEach { entry ->
                    put(JSONObject().apply {
                        put("time", entry.time)
                        put("title", entry.title)
                    })
                }
            })
        }
        if (mood != null) {
            put("mood", JSONObject().apply {
                put("score", mood.score)
                put("label", mood.label)
            })
        }
        if (memoryHits.isNotEmpty()) {
            put("memory", JSONArray().apply {
                memoryHits.forEach { hit ->
                    put(JSONObject().apply {
                        put("id", hit.id)
                        put("text", hit.text)
                        put("score", hit.score)
                    })
                }
            })
        }
    }
}

/** "本机压根没有聊天记录"的哨兵值：它不是一个可以报给安知的分钟数 */
const val NEVER_CHATTED_MINUTES = 9999L

/** 把"多久没聊了"并进 time 那一格。 */
fun timeWithSilence(time: String, minutesSinceLastChat: Long): String = when {
    minutesSinceLastChat <= 0L -> time
    minutesSinceLastChat >= NEVER_CHATTED_MINUTES -> "$time（从没跟你聊过）"
    else -> "$time（距上次聊天 ${humanDuration(minutesSinceLastChat)}）"
}

/** 安知要读的是自然语言，不是让它自己换算"10080 分钟" */
private fun humanDuration(minutes: Long): String = when {
    minutes < 60L -> "$minutes 分钟"
    minutes < 24L * 60 -> "${minutes / 60L} 小时"
    else -> "${minutes / (24L * 60)} 天"
}

// ── 子数据类 ──

data class CamiState(
    val foregroundApp: String,
    val screenOn: Boolean,
    val battery: Int
)

data class WeatherInfo(
    val condition: String,  
    val temp: Int           
)

data class CalendarEntry(
    val time: String,   
    val title: String   
)

data class MoodInfo(
    val score: Float,   
    val label: String   
)

data class MemoryHit(
    val id: String,
    val text: String,
    val score: Float
)
