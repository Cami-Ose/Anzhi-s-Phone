package com.anzhi.os.chat

import android.content.Context
import android.util.Log
import com.anzhi.os.AnzhiSessionStore
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.cdp.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 安知聊天会话——消息流编排器。 */
class AnzhiChatSession(
    private val context: Context,
    private val sessionStore: AnzhiSessionStore,
    private val brainProvider: AnzhiBrainProvider,
    private val scope: CoroutineScope
) {
    companion object {
        private const val TAG = "AnzhiChatSession"
    }

    // ── 会话状态 ──

    private var currentSessionId: String = ""

    /** 当前对话快照 */
    @Volatile
    private var activeSnapshot: ConversationSnapshot? = null

    private val isProcessing = AtomicBoolean(false)

    private val isCancelled = AtomicBoolean(false)

    /** 会话代次。 */
    private val generation = AtomicInteger(0)

    var onStateChanged: ((ChatState) -> Unit)? = null
    var onReplyReceived: ((anzhiReply: String, camiText: String) -> Unit)? = null

    enum class ChatState {
        IDLE,           
        LOCKED,         
        SEARCHING,      
        THINKING,       
        REPLYING,       
        DISCONNECTED    
    }

    // ── 公开方法 ──

    fun initSession(sessionId: String? = null) {
        currentSessionId = sessionId ?: UUID.randomUUID().toString()

        sessionStore.createSession(currentSessionId)
        Log.i(TAG, "聊天会话初始化: $currentSessionId")
    }

    fun getSessionId(): String = currentSessionId

    /** 加载当前会话的历史消息（JSON 数组字符串）。 */
    fun loadHistory(): String {
        if (currentSessionId.isEmpty()) return "[]"
        val json = sessionStore.getSessionHistoryJson(currentSessionId, 100)
        return json.toString()
    }

    /** 切换到指定会话。 */
    fun switchSession(sessionId: String): String {
        currentSessionId = sessionId
        Log.i(TAG, "切换到会话: $sessionId")
        return loadHistory()
    }

    fun isBusy(): Boolean = isProcessing.get()

    /** 处理 Cami 发送的消息——完整消息流。 */
    suspend fun processMessage(
        userMessage: String,
        snapshotSource: SnapshotSource
    ): Pair<String, String>? {
        if (isProcessing.getAndSet(true)) {
            Log.w(TAG, "已有进行中的请求，忽略新消息")
            return null
        }
        isCancelled.set(false)
        val myGen = generation.get()

        try {

            emitState(ChatState.LOCKED)

            val snapshot = freezeSnapshot(snapshotSource)
            activeSnapshot = snapshot
            Log.d(TAG, "快照已冻结: time=${snapshot.timeDisplay}")

            emitState(ChatState.THINKING)
            val chatResult = brainProvider.chat(snapshot, userMessage, 60)
                ?: return null

            if (generation.get() != myGen) {
                Log.i(TAG, "本轮已过期（会话被新建/销毁），丢弃回复：${chatResult.text.length} chars")
                return null
            }
            val reply = chatResult.text

            val camiText = userMessage  
            val cleanReply = reply.trim()

            emitState(ChatState.REPLYING)

            try {
                onReplyReceived?.invoke(cleanReply, camiText)
            } catch (e: Exception) {
                Log.w(TAG, "回复回调失败（回复本身是好的）: ${e.javaClass.simpleName} ${e.message}")
            }

            persistTurnQuietly(userMessage, cleanReply)

            Log.i(TAG, "聊天轮次完成: session=$currentSessionId, reply=${cleanReply.length} chars")
            return Pair(cleanReply, camiText)

        } catch (e: CancellationException) {
            Log.w(TAG, "聊天请求被取消")
            isCancelled.set(true)
            return null
        } catch (e: Exception) {
            Log.e(TAG, "聊天处理异常: ${e.message}", e)
            return null
        } finally {

            if (generation.get() == myGen) {
                isProcessing.set(false)
                activeSnapshot = null
                if (!isCancelled.get()) {
                    emitState(ChatState.IDLE)
                }
            } else {
                Log.i(TAG, "过期轮次收尾：不清锁、不发状态（新一代已经在跑）")
            }
        }
    }

    fun cancelCurrent() {
        isCancelled.set(true)
        Log.i(TAG, "取消当前聊天请求")
    }

    fun destroy() {
        Log.i(TAG, "聊天会话销毁: $currentSessionId")
        cancelCurrent()

        generation.incrementAndGet()

        isProcessing.set(false)
        activeSnapshot = null
    }

    // ── 内部：消息流各步骤 ──

    /** Step 2: 冻结对话快照。 */
    private fun freezeSnapshot(source: SnapshotSource): ConversationSnapshot {
        return ConversationSnapshot(
            timeDisplay = buildTimeDisplay(),
            timestampMs = System.currentTimeMillis(),
            minutesSinceLastChat = source.minutesSinceLastChat,
            location = source.location,
            cami = CamiState(
                foregroundApp = source.foregroundApp,
                screenOn = source.screenOn,
                battery = source.battery
            ),
            weather = source.weather,
            upcomingCalendar = source.upcomingCalendar,
            mood = source.mood,
            memoryHits = emptyList(),  
            extra = JSONObject()
        )
    }

    // ── 内部：工具方法 ──

    /** 存这一轮的三条历史，失败只记日志。 */
    private fun persistTurnQuietly(userMessage: String, cleanReply: String) {
        try {
            sessionStore.createSession(currentSessionId)
            sessionStore.addMessage(currentSessionId, "user", userMessage)
            sessionStore.addMessage(currentSessionId, "assistant", cleanReply)

            sessionStore.setTitleIfBlank(currentSessionId, userMessage)
        } catch (e: Exception) {
            Log.w(TAG, "存会话历史失败（回复本身是好的）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun emitState(state: ChatState) {

        try {
            onStateChanged?.invoke(state)
        } catch (e: Exception) {
            Log.w(TAG, "状态回调失败（继续）: ${e.javaClass.simpleName} ${e.message}")
        }
        Log.d(TAG, "状态: $state")
    }

    private fun buildTimeDisplay(): String {
        val cal = java.util.Calendar.getInstance()
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val minute = cal.get(java.util.Calendar.MINUTE)
        val dayOfWeek = when (cal.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.MONDAY -> "周一"
            java.util.Calendar.TUESDAY -> "周二"
            java.util.Calendar.WEDNESDAY -> "周三"
            java.util.Calendar.THURSDAY -> "周四"
            java.util.Calendar.FRIDAY -> "周五"
            java.util.Calendar.SATURDAY -> "周六"
            java.util.Calendar.SUNDAY -> "周日"
            else -> ""
        }

        return "${String.format(java.util.Locale.US, "%02d", hour)}:" +
               "${String.format(java.util.Locale.US, "%02d", minute)} $dayOfWeek"
    }
}

/** 快照数据源——由 Activity 在每次发送消息时冻结。 */
data class SnapshotSource(
    val minutesSinceLastChat: Int,
    val location: String,
    val foregroundApp: String,
    val screenOn: Boolean,
    val battery: Int,
    val weather: WeatherInfo?,
    val upcomingCalendar: List<CalendarEntry>,
    val mood: MoodInfo?
)
