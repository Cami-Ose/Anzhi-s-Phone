package com.anzhi.os

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.CalendarContract
import android.util.Log
import com.anzhi.os.dashboard.DashboardFeeds

/**
 * 日程快到点了叫我。
 *
 * 以前 `AnzhiWakeManager.onCalendarEventDue()` 有实现、有日志、有紧急唤醒开关，
 * **但没有任何东西会调它** —— 日程那一栏只能被动塞进唤醒上下文，
 * 「你快开会了」要等她下一次因为别的原因醒来才可能说出口。
 *
 * 这里补那个定时源：每次排**最近的一条**，响过再排下一条。
 *
 * 为什么只排一条：`AlarmManager` 的精确闹钟有配额，一天排十几条会被系统降级。
 * 而且「最近的会议」是唯一对当下有用的一条，后面那些到时会重新排。
 *
 * 落地原则同 `AnzhiMicProbe`：**拿不到就什么都不做**，不拿假时间凑数。
 */
object AnzhiCalendarWatch {

    private const val TAG = "AnzhiCalendarWatch"

    /** 提前多久说。日程是「15:00 开会」，14:45 提一句还来得及动身。 */
    const val LEAD_MINUTES = 15

    /** 独立 action —— 跟唤醒闹钟共用会被 `FLAG_UPDATE_CURRENT` 互相覆盖。 */
    const val ACTION_CALENDAR_DUE = "com.anzhi.os.action.CALENDAR_DUE"

    /** 独立 requestCode，理由同上。 */
    private const val REQUEST_CODE = 0x0A11

    /** 运行时注册的接收器 —— 能闭包捕获 wakeManager，不用绕单例。 */
    private var receiver: BroadcastReceiver? = null

    /** 日历变了就重排；不然她改了会议时间，要等下一次响才生效。 */
    private var observer: android.database.ContentObserver? = null

    /** 开机 / 服务起来时挂一次。重复调用无副作用。 */
    fun attach(context: Context, wakeManager: AnzhiWakeManager) {
        if (receiver != null) return

        val r = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != ACTION_CALENDAR_DUE) return
                Log.i(TAG, "日程提醒闹钟触发")
                onDue(context, wakeManager)
            }
        }
        try {
            context.registerReceiver(
                r, IntentFilter(ACTION_CALENDAR_DUE), Context.RECEIVER_NOT_EXPORTED
            )
            receiver = r
        } catch (e: Exception) {
            Log.e(TAG, "注册日程接收器失败: ${e.javaClass.simpleName} ${e.message}")
            return
        }

        // 日历一变就重排 —— 否则她改了会议时间，闹钟还停在旧的那个点上
        try {
            val obs = object : android.database.ContentObserver(
                android.os.Handler(android.os.Looper.getMainLooper())
            ) {
                override fun onChange(selfChange: Boolean) {
                    Log.i(TAG, "日历变了，重排")
                    runCatching { reschedule(context, wakeManager) }
                        .onFailure { e ->
                            Log.w(TAG, "重排失败: ${e.javaClass.simpleName} ${e.message}")
                        }
                }
            }
            context.contentResolver.registerContentObserver(
                CalendarContract.Events.CONTENT_URI, true, obs
            )
            observer = obs
        } catch (e: Exception) {
            Log.w(TAG, "日历观察者没挂上（改会议时间不会立刻重排）: ${e.message}")
        }

        reschedule(context, wakeManager)
    }

    fun detach(context: Context) {
        observer?.let {
            runCatching { context.contentResolver.unregisterContentObserver(it) }
                .onFailure { e -> Log.w(TAG, "注销日历观察者失败: ${e.message}") }
        }
        observer = null
        receiver?.let {
            runCatching { context.unregisterReceiver(it) }
                .onFailure { e -> Log.w(TAG, "注销日程接收器失败: ${e.message}") }
        }
        receiver = null
    }

    /** 排出下一条要提醒的日程。 */
    fun reschedule(context: Context, wakeManager: AnzhiWakeManager?) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        if (am == null) {
            Log.w(TAG, "没有 AlarmManager，日程提醒排不了")
            return
        }

        // 未来 24 小时内最近的一条；再远的事情，明天这一轮会重排到它
        val next = DashboardFeeds.readCalendar(context, hoursAhead = 24, limit = 12)
            .filter { !it.allDay && it.startTime > System.currentTimeMillis() }
            .minByOrNull { it.startTime }

        if (next == null) {
            Log.i(TAG, "未来 24 小时没有抓紧的日程，不排")
            cancelAlarm(context, am)
            return
        }

        val now = System.currentTimeMillis()
        val dueMs = next.startTime - LEAD_MINUTES * 60_000L

        if (dueMs <= now) {
            // 提醒点过了、会议还没开始 —— 现在就提，别等
            val minutesLeft = ((next.startTime - now) / 60_000L).toInt()
            Log.i(TAG, "日程「${next.title}」的提醒点已过（还有 ${minutesLeft}min），立刻提")
            wakeManager?.onCalendarEventDue(next.title, minutesLeft)
            // 这条处理掉了，排它之后的那一条
            armAt(context, am, next.startTime + 60_000L, REQUEST_CODE)
            return
        }

        armAt(context, am, dueMs, REQUEST_CODE)
        val lead = ((next.startTime - now) / 60_000L).toInt()
        Log.i(TAG, "日程「${next.title}」还有 ${lead}min，${LEAD_MINUTES}min 前提醒")
    }

    /** 闹钟响了：查当下真有什么日程，交回唤醒层，再排下一条。 */
    private fun onDue(context: Context, wakeManager: AnzhiWakeManager) {
        val due = DashboardFeeds.readCalendar(context, hoursAhead = 1, limit = 4)
            .filter { !it.allDay && it.startTime > System.currentTimeMillis() }
            .minByOrNull { it.startTime }

        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

        if (due == null) {
            Log.i(TAG, "闹钟响了但当下没有抓紧的日程（可能刚被删），不打扰")
            if (am != null) reschedule(context, wakeManager)
            return
        }

        val minutesLeft = ((due.startTime - System.currentTimeMillis()) / 60_000L).toInt()
        wakeManager.onCalendarEventDue(due.title, minutesLeft)
        if (am != null) armAt(context, am, System.currentTimeMillis() + 60_000L, REQUEST_CODE)
    }

    private fun armAt(context: Context, am: AlarmManager, atMs: Long, requestCode: Int) {
        val intent = Intent(ACTION_CALENDAR_DUE).apply { setPackage(context.packageName) }
        val pi = PendingIntent.getBroadcast(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        if (am.canScheduleExactAlarms()) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        } else {
            Log.w(TAG, "精确闹钟被拒，日程提醒退化为非精确窗口（可能偏后）")
            am.setWindow(AlarmManager.RTC_WAKEUP, atMs, 5 * 60_000L, pi)
        }
    }

    private fun cancelAlarm(context: Context, am: AlarmManager) {
        val intent = Intent(ACTION_CALENDAR_DUE).apply { setPackage(context.packageName) }
        val pi = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(pi)
        pi.cancel()
    }
}
