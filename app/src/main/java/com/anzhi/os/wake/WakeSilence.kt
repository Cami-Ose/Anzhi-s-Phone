package com.anzhi.os.wake

/* ---- 沉默窗口：在线静默的拉取与冷却（自 AnzhiWakeManager） ---- */

import android.util.Log
import com.anzhi.os.AnzhiAuditLog

private const val TAG = "AnzhiWakeManager"

/** 沉默冷却时长：几天没聊天就进入静默，不再主动唤醒。 */
private const val SILENCE_COOLDOWN_HOURS = 4L
private const val SILENCE_COOLDOWN_MS = SILENCE_COOLDOWN_HOURS * 3600 * 1000L

private const val KEY_SILENCE_START = "silence_start"
private const val KEY_LAST_CHAT_TIME = "last_chat_time"

/**
 * 检查是否处于沉默冷却期。
 *
 * 到期的沉默顺手清掉，免得下次还要再判一遍。
 */
internal fun WakeDbHelper.isInSilenceCooldown(auditLog: AnzhiAuditLog): Boolean {
    maybeStartSilenceCooldown(auditLog)

    val silenceStart = get(KEY_SILENCE_START, "0").toLongOrNull() ?: 0L
    if (silenceStart == 0L) return false

    val now = System.currentTimeMillis()
    val elapsed = now - silenceStart
    if (elapsed >= SILENCE_COOLDOWN_MS) {
        persist(KEY_SILENCE_START, "0")
        Log.i(TAG, "沉默冷却已到期（${elapsed / 3600_000L}h），本轮放行")
        return false
    }
    return true
}

/** 检查是否满足沉默冷却的进入条件。 */
internal fun WakeDbHelper.maybeStartSilenceCooldown(auditLog: AnzhiAuditLog) {
    val lastChatTime = get(KEY_LAST_CHAT_TIME, "0").toLongOrNull() ?: 0L
    if (lastChatTime == 0L) return

    val now = System.currentTimeMillis()
    val elapsedHours = (now - lastChatTime) / 3600_000L

    if (elapsedHours >= SILENCE_COOLDOWN_HOURS) {
        if (get(KEY_SILENCE_START, "0").toLongOrNull() == 0L) {
            persist(KEY_SILENCE_START, now.toString())
            Log.i(TAG, "进入沉默冷却期 (${elapsedHours}h 未聊天)")
            auditLog.log("wake_silence_start", "${elapsedHours}h")
        }
    }
}
