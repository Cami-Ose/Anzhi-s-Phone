package com.anzhi.os.wake

/* ---- 定时：闹钟武装、心跳、间隔计算（自 AnzhiWakeManager） ---- */

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.anzhi.os.AnzhiAuditLog
import kotlin.random.Random

private const val TAG = "AnzhiWakeManager"

private const val WAKE_MIN_MINUTES = 60L
private const val WAKE_MAX_MINUTES = 180L
private const val DEFAULT_NEXT_WAKE_MINUTES = 90
private const val WAKE_MINUTES_KNOB_KEY = "anzhi_wake_minutes"

private const val KEY_LAST_WAKE_TIME = "last_wake_time"
private const val KEY_NEXT_WAKE_MINUTES = "next_wake_minutes"

/**
 * 唤醒定时器。
 *
 * 间隔有两个来源：运行时旋钮 `anzhi_wake_minutes` 压过 DB 里安知给的数。
 * 旋钮是给她临时调试验用的，改完不用等下一轮对话。
 */
internal class WakeScheduler(
    private val context: Context,
    private val db: WakeDbHelper,
    private val auditLog: AnzhiAuditLog,
    private val alarmAction: String,
    private val formatEta: (Long) -> String,
) {
    private val alarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun scheduleNextWake(delayMinutes: Int) {
        val requested = knobIntervalMinutesOrNull() ?: delayMinutes
        val clamped = requested.coerceIn(WAKE_MIN_MINUTES.toInt(), WAKE_MAX_MINUTES.toInt())
        db.persist(KEY_NEXT_WAKE_MINUTES, clamped.toString())
        armWakeAlarm(clamped)
    }

    /** 运行时旋钮 `anzhi_wake_minutes`：>0 时把它当作唤醒间隔，压过 DB 里安知给的数 */
    fun knobIntervalMinutesOrNull(): Int? {
        val raw = try {
            Settings.Secure.getInt(context.contentResolver, WAKE_MINUTES_KNOB_KEY, 0)
        } catch (e: Exception) {
            Log.w(TAG, "读旋钮 $WAKE_MINUTES_KNOB_KEY 失败，按未设置处理: ${e.message}")
            0
        }
        if (raw <= 0) return null
        val clamped = raw.coerceIn(WAKE_MIN_MINUTES.toInt(), WAKE_MAX_MINUTES.toInt())
        if (clamped != raw) {
            Log.i(
                TAG,
                "唤醒间隔旋钮 anzhi_wake_minutes=${raw} 越界 ⇒ 钳制为 ${clamped}min" +
                    "（允许 $WAKE_MIN_MINUTES~$WAKE_MAX_MINUTES）",
            )
        }
        Log.d(
            TAG,
            "唤醒间隔旋钮生效：${clamped}min（覆盖 DB 现值 " +
                "${db.get(KEY_NEXT_WAKE_MINUTES, "0")}min）",
        )
        return clamped
    }

    /** 只把闹钟排到"距现在 N 分钟后"，不碰 DB 里的间隔。 */
    fun armWakeAlarm(delayMinutes: Int) {
        val triggerAtMs = SystemClock.elapsedRealtime() + delayMinutes * 60_000L
        val intent = Intent(alarmAction).apply {
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        if (alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtMs,
                pendingIntent,
            )
        } else {
            Log.e(TAG, "精确闹钟被拒（canScheduleExactAlarms=false），退化为非精确窗口，唤醒时间可能大幅偏后")
            auditLog.log("wake_exact_alarm_denied", "delay=${delayMinutes}min")
            alarmManager.setWindow(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtMs,
                delayMinutes * 60_000L / 3,
                pendingIntent,
            )
        }

        Log.i(TAG, "下次唤醒: ${delayMinutes}min 后 (预计 ${formatEta(triggerAtMs)})")
        auditLog.log("wake_scheduled", "delay=${delayMinutes}min")
    }

    fun cancelWakeAlarm() {
        val intent = Intent(alarmAction).apply {
            setPackage(context.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        alarmManager.cancel(pendingIntent)
    }

    /** 从库里恢复定时器：没记录就随机排一个首次唤醒，过期了就立刻重排。 */
    fun scheduleNextWakeFromDb() {
        val lastWakeTime = db.get(KEY_LAST_WAKE_TIME, "0").toLongOrNull() ?: 0L
        val nextWakeMinutes = knobIntervalMinutesOrNull()
            ?: (db.get(KEY_NEXT_WAKE_MINUTES, "0").toIntOrNull() ?: 0)

        if (lastWakeTime == 0L || nextWakeMinutes == 0) {
            val initialDelay = Random.nextLong(WAKE_MIN_MINUTES, WAKE_MAX_MINUTES + 1)
            Log.i(TAG, "首次启动，${initialDelay}min 后首次唤醒")
            scheduleNextWake(initialDelay.toInt())
            return
        }

        val now = System.currentTimeMillis()
        val elapsedMinutes = (now - lastWakeTime) / 60_000L

        if (elapsedMinutes >= nextWakeMinutes) {
            scheduleNextWake(nextWakeMinutes)
            Log.i(
                TAG,
                "已过唤醒时间 (${elapsedMinutes}min ≥ " +
                    "${nextWakeMinutes}min)，闹钟已重排；本轮补触发由冷启动恢复那条负责",
            )
        } else {
            val remaining = nextWakeMinutes - elapsedMinutes.toInt()
            Log.i(TAG, "恢复定时器: ${remaining}min 后唤醒（间隔保持 ${nextWakeMinutes}min）")
            armWakeAlarm(remaining)
        }
    }

    /** 心跳续排：本轮不发话，下次闹钟也照排。 */
    fun keepHeartbeatAlive(why: String) {
        val minutes = knobIntervalMinutesOrNull()
            ?: (db.get(KEY_NEXT_WAKE_MINUTES, "0").toIntOrNull()
                ?.takeIf { it > 0 } ?: DEFAULT_NEXT_WAKE_MINUTES)
        Log.i(TAG, "$why：本轮不发话，定时器照常续排 (${minutes}min 后)")
        scheduleNextWake(minutes)
    }

    /** 某个时间戳键距今多少分钟；没记过回 -1。 */
    fun minutesSinceKey(key: String): Long {
        val t = db.get(key, "0").toLongOrNull() ?: 0L
        if (t == 0L) return -1L
        return (System.currentTimeMillis() - t) / 60_000L
    }
}
