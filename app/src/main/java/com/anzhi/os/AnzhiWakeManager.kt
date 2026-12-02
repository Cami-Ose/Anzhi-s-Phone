package com.anzhi.os

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.hardware.Sensor
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import com.anzhi.os.cdp.timeWithSilence
import com.anzhi.os.wake.WakeBrainStream
import com.anzhi.os.wake.WakeDbHelper
import com.anzhi.os.wake.WakeProbe
import com.anzhi.os.wake.WakeScheduler
import com.anzhi.os.wake.computeMinutesSinceLastChat
import com.anzhi.os.wake.ingestBoardInto
import com.anzhi.os.wake.purgeExpiredBoard
import com.anzhi.os.wake.restoreState
import com.anzhi.os.wake.get
import com.anzhi.os.wake.isInSilenceCooldown
import com.anzhi.os.wake.maybeStartSilenceCooldown
import com.anzhi.os.wake.persist
import com.anzhi.os.wake.persistAll
import kotlinx.coroutines.*import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** 安知唤醒管理器 — 自触发系统。 */
class AnzhiWakeManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val auditLog: AnzhiAuditLog
) {
    /** 唤醒轮的后台上行（信息板 / 审计）；buildWakeContext 是同步的，不能让网络卡住它。 */
    private val pool = Executors.newSingleThreadExecutor()

    companion object {
        private const val TAG = "AnzhiWakeManager"

        /** 唤醒通知点击后带进 Chat Activity 的两个 extra */
        const val EXTRA_FROM_WAKE = "from_wake"
        const val EXTRA_WAKE_TEXT = "wake_text"

        // ── 定时参数 ──

        private const val WAKE_MIN_MINUTES = 60L

        private const val WAKE_MAX_MINUTES = 180L

        private const val DEFAULT_NEXT_WAKE_MINUTES = 90
        /** 运行时旋钮（Settings.Secure，`adb shell settings put secure anzh… */
        private const val WAKE_MINUTES_KNOB_KEY = "anzhi_wake_minutes"

        // ── 事件检测参数 ──

        private const val APP_SWITCH_THRESHOLD = 5

        private const val CONTINUOUS_USE_THRESHOLD_MIN = 120L

        private const val BATTERY_LOW_THRESHOLD = 15

        private const val CPU_OVERHEAT_THRESHOLD = 50

        private const val APP_SWITCH_WINDOW_MS = 30_000L

        // ── 沉默冷却参数 ──

        private const val SILENCE_COOLDOWN_HOURS = 4L

        private const val SILENCE_COOLDOWN_MS = SILENCE_COOLDOWN_HOURS * 3600 * 1000L
        /** 问线上沉默时钟的超时。 */
        private const val SILENCE_FETCH_CONNECT_MS = 4_000
        private const val SILENCE_FETCH_READ_MS = 4_000

        // ── 以脑侧为准 ──
        /** 脑侧已经说出口的那一条（`pending_message` 的 ts）。 */
        private const val KEY_BRAIN_SPOKE_TS = "brain_spoke_ts"
        /** 脑侧那条话**没有音色字段**（`pending_message` 只有 text/ts/chat_id） */
        private const val BRAIN_SPEAK_VOICE_TAG = "brain"

        // ── 网关 SSE 长连接新开的一档）：手机当"网页之外的第二个听众" ──
        /** 旋钮：手机要不要连网关那条广播（`GET /events`）。 */
        const val BRAIN_PUSH_KEY = "anzhi_brain_push_sse"

        // ── 通知 ──
        private const val WAKE_NOTIFICATION_ID = 3001
        private const val WAKE_CHANNEL_ID = "anzhi_wake"
        private const val WAKE_CHANNEL_NAME = "安知唤醒"

        const val VIBRATE_KEY = "anzhi_speak_vibrate"
        private const val VIBRATE_DEFAULT = 0

        // ── AlarmManager Action ──
        const val ACTION_WAKE_ALARM = "com.anzhi.os.action.WAKE_ALARM"

        // ── 状态检查间隔 ──

        private const val CONTINUOUS_USE_CHECK_INTERVAL_MS = 60_000L

        private const val COLD_START_WAKE_DELAY_MS = 10_000L

        // ── Wake State Keys（SQLite key-value 存储） ──
        private const val KEY_LAST_WAKE_TIME = "last_wake_time"
        private const val KEY_NEXT_WAKE_MINUTES = "next_wake_minutes"
        private const val KEY_SILENCE_START = "silence_start"
        private const val KEY_LAST_CHAT_TIME = "last_chat_time"
        private const val KEY_APP_SWITCH_COUNT = "app_switch_count"
        private const val KEY_APP_SWITCH_WINDOW_START = "app_switch_window_start"
        private const val KEY_SESSION_START_TIME = "session_start_time"
        private const val KEY_LAST_APP = "last_app"
        private const val KEY_CONSECUTIVE_SILENCE = "consecutive_silence"
        private const val KEY_CAMI_DISMISSED = "cami_dismissed"

        // ── 号码 / 收发室（SIM 轨，新开的一档） ──
        private const val KEY_LAST_SMS_FROM = "last_sms_from"
        private const val KEY_LAST_SMS_BODY = "last_sms_body"
        private const val KEY_LAST_SMS_AT = "last_sms_at"
        /** 这条已经带进过唤醒上下文了 —— 没有它，同一条验证码会被每轮念一遍 */
        private const val KEY_SMS_RELAYED_AT = "sms_relayed_at"
        /** 主人的号码：只有它命中才把安知叫醒。 */
        private const val KEY_SMS_OWNER = "sms_owner_number"
        /** 入料总开关：0 = 收到的短信直接丢弃，连表都不写 */
        private const val KEY_SMS_INGEST = "sms_ingest"
        /** 命中主人号要不要立刻跑一轮（走冷却闸，不谎报紧急） */
        private const val KEY_SMS_WAKE = "sms_wake_on_owner"


        /** 今天 00:00 的毫秒时间戳（按本机时区）。审计按天汇总用它切日。 */
        fun startOfToday(): Long {
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }

        @Volatile
        private var staticDb: WakeDbHelper? = null

        /** "Cami 跟安知聊过了" —— 沉默冷却清零的兜底路径。 */
        fun markCamiChatted(context: Context) {
            try {
                val db = (staticDb ?: WakeDbHelper(context).also { staticDb = it }).writableDatabase
                val pairs = listOf(
                    KEY_LAST_CHAT_TIME to System.currentTimeMillis().toString(),
                    KEY_SILENCE_START to "0",
                    KEY_CONSECUTIVE_SILENCE to "0",
                    KEY_CAMI_DISMISSED to "false",
                )

                db.beginTransaction()
                try {
                    val failed = mutableListOf<String>()
                    pairs.forEach { (k, v) ->
                        val values = ContentValues().apply {
                            put("key", k)
                            put("value", v)
                        }
                        val rowId = db.insertWithOnConflict(
                            "wake_state", null, values, SQLiteDatabase.CONFLICT_REPLACE
                        )
                        if (rowId == -1L) failed.add(k)
                    }
                    if (failed.isEmpty()) {
                        db.setTransactionSuccessful()
                        Log.i(TAG, "沉默冷却清零已落库（ManagerService 实例不在，走兜底路径）")
                    } else {
                        Log.e(TAG, "沉默冷却清零没落全，整组回滚: 没写的 ${failed.joinToString(",")}")
                    }
                } finally {
                    runCatching { db.endTransaction() }
                }
            } catch (e: Exception) {
                Log.e(TAG, "沉默冷却清零落库失败: ${e.message}")
            }
        }

        /** 短信入料的兜底落库：ManagerService 实例不在时（装完新 APK、被低内存杀掉 */
        fun recordIncomingSms(context: Context, from: String, body: String) {
            try {
                val db = (staticDb ?: WakeDbHelper(context).also { staticDb = it }).writableDatabase
                val pairs = listOf(
                    KEY_LAST_SMS_FROM to from,
                    KEY_LAST_SMS_BODY to body,
                    KEY_LAST_SMS_AT to System.currentTimeMillis().toString(),
                )
                db.beginTransaction()
                try {
                    val failed = mutableListOf<String>()
                    pairs.forEach { (k, v) ->
                        val values = ContentValues().apply {
                            put("key", k)
                            put("value", v)
                        }
                        val rowId = db.insertWithOnConflict(
                            "wake_state", null, values, SQLiteDatabase.CONFLICT_REPLACE
                        )
                        if (rowId == -1L) failed.add(k)
                    }
                    if (failed.isEmpty()) {
                        db.setTransactionSuccessful()
                        Log.i(TAG, "短信已兜底落库：发送方 ${from.length} 字符、正文 ${body.length} 字符（正文不入日志；ManagerService 实例不在）")
                    } else {
                        Log.e(TAG, "短信三键没落全，整组回滚: 没写的 ${failed.joinToString(",")}")
                    }
                } finally {
                    runCatching { db.endTransaction() }
                }

                // 信息板照进 —— 兜底路径正是"服务刚被杀"那一刻，取件码/验证码最容易在这里丢掉。
                runCatching { ingestBoardInto({ db }, body, System.currentTimeMillis()) }
            } catch (e: Exception) {
                Log.e(TAG, "短信落库失败: ${e.message}")
            }
        }


        /**
         * 通知正文入板的静态兜底：ManagerService 实例不在时也要收。
         *
         * 通知助手的进程和 ManagerService 不是一条命 —— 服务被杀掉之后通知还在往这儿流，
         * 那正是取件码最容易丢掉的时候。
         */
        fun recordBoardText(context: Context, text: String) {
            try {
                val db = (staticDb ?: WakeDbHelper(context).also { staticDb = it }).writableDatabase
                ingestBoardInto({ db }, text, System.currentTimeMillis())
            } catch (e: Exception) {
                Log.w(TAG, "通知入信息板失败（兜底路径）: ${e.message}")
            }
        }

        /** 号码打码：日志里只留后四位，其余抹成 *（验证码类短信的发送方也是个人信息） */
        fun maskNumber(raw: String): String {
            val digits = raw.trim()
            return if (digits.length <= 4) "***" else "*".repeat(digits.length - 4) + digits.takeLast(4)
        }

        /** 号码归一：只留数字，再去掉 `+86` / `0086` / 前导 0 这类国码前缀。 */
        fun normalizePhone(raw: String): String {
            val digits = raw.filter { it.isDigit() }
            return when {
                digits.startsWith("0086") && digits.length > 4 -> digits.substring(4)
                digits.startsWith("86") && digits.length == 13 -> digits.substring(2)
                else -> digits
            }
        }

        /** 这三键是短信轨的全部旋钮，也是 shell 写入通道唯一认的键 */
        private val SMS_KNOBS = setOf(KEY_SMS_OWNER, KEY_SMS_INGEST, KEY_SMS_WAKE)

        /** 短信旋钮的写库通道 —— 调用方只有那颗只认 adb shell 的别名 */
        fun setSmsKnob(context: Context, key: String, value: String): Boolean {
            if (key !in SMS_KNOBS) {
                Log.w(TAG, "拒绝写入非短信旋钮：$key")
                return false
            }
            if ((key == KEY_SMS_INGEST || key == KEY_SMS_WAKE) && value != "0" && value != "1") {
                Log.w(TAG, "拒绝非法开关值（$key 只认 0/1）")
                return false
            }

            val stored = if (key == KEY_SMS_OWNER) {
                val norm = normalizePhone(value)
                if (norm.isEmpty()) {
                    Log.w(TAG, "拒绝写入空号码（$KEY_SMS_OWNER 归一后一个数字都没有）")
                    return false
                }
                norm
            } else {
                value
            }
            return try {
                val db = (staticDb ?: WakeDbHelper(context).also { staticDb = it }).writableDatabase
                val values = ContentValues().apply {
                    put("key", key)
                    put("value", stored)
                }

                val rowId = db.insertWithOnConflict("wake_state", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                if (rowId == -1L) {
                    Log.e(TAG, "短信旋钮没写进去（$key）：insert 返回 -1")
                    false
                } else {
                    val shown = if (key == KEY_SMS_OWNER) maskNumber(stored) else stored
                    Log.i(TAG, "短信旋钮已写：$key=$shown")
                    true
                }
            } catch (e: Exception) {
                Log.e(TAG, "短信旋钮写入失败: ${e.message}")
                false
            }
        }

        /** 回显三键现值（号码打码）：写完当场能核对，不用猜有没有落库 */
        fun peekSmsKnobs(context: Context): String {
            val out = LinkedHashMap<String, String>()
            try {
                val db = (staticDb ?: WakeDbHelper(context).also { staticDb = it }).readableDatabase
                SMS_KNOBS.forEach { key ->
                    var v = ""
                    db.rawQuery("SELECT value FROM wake_state WHERE key = ?", arrayOf(key)).use { c ->
                        if (c.moveToFirst()) v = c.getString(0)
                    }
                    out[key] = if (key == KEY_SMS_OWNER && v.isNotEmpty()) maskNumber(v) else if (v.isEmpty()) "(未设)" else v
                }
            } catch (e: Exception) {
                Log.e(TAG, "短信旋钮回显失败: ${e.message}")
                return "读取失败"
            }
            return out.entries.joinToString(" ") { "${it.key}=${it.value}" }
        }
    }

    // ── 内部组件 ──

    private val dbHelper = WakeDbHelper(context)

    // ── 硬件读数（转调 wake/WakeContext.kt） ──

    private val probe by lazy { WakeProbe(context) { isScreenOn } }

    /** 最近一次 CPU 温度（°C）；null = 还没收到过可信读数。 */
    @Volatile
    private var cpuTempC: Int? = null

    /** 上一次已经把审计递上 VPS 的那一天（当天 00:00 时间戳）；一天只递一次。 */
    @Volatile
    private var lastAuditPushDay: Long = 0L
    private val alarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private val scheduler by lazy {
        WakeScheduler(context, dbHelper, auditLog, ACTION_WAKE_ALARM) { formatEta(it) }
    }
    private val notificationManager =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val powerManager =
        context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var alarmReceiver: BroadcastReceiver? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var continuousUseJob: Job? = null

    /** 网关 SSE 那条长连接的协程。 */
    private var brainPushJob: Job? = null

    @Volatile
    private var running = false

    /** 唤醒互斥锁——防止重复触发 */
    private val wakingLock = AtomicBoolean(false)

    /** 归还唤醒互斥锁（[triggerWake] 的调用方在"这一轮根本没跑起来"时必须调它）。 */
    fun releaseWakeLock(reason: String) {
        if (wakingLock.compareAndSet(true, false)) {
            Log.w(TAG, "唤醒互斥锁已归还（$reason）—— 这一轮没跑起来")
        }
    }

    // ── 内存状态（从 DB 恢复，运行中在内存更新） ──

    @Volatile private var currentAppSwitchCount = 0
    @Volatile private var appSwitchWindowStart = 0L
    @Volatile private var sessionStartTime = 0L
    @Volatile private var lastApp: String = ""
    @Volatile private var isScreenOn = false
    @Volatile private var lowBatteryWarned = false
    @Volatile private var overheatWarned = false
    @Volatile private var continuousUseWarned = false

    // ── 回调 ──

    /** 唤醒触发回调。 */
    var onWakeTriggered: ((context: JSONObject) -> Unit)? = null

    /** speak action 回调。 */
    var onSpeakRequested: ((text: String, isEmergency: Boolean) -> Unit)? = null

    /** 唤醒通知被点击时启动的 Activity 类名（默认 Chat Activity）。 */
    var chatActivityClassName: String = "com.anzhi.os.chat.AnzhiChatActivity"

    // ── 生命周期 ──

    /** 启动唤醒系统。 */
    fun start() {
        if (running) {
            Log.w(TAG, "唤醒系统已运行，忽略重复 start()")
            return
        }
        running = true

        restoreState()

        createNotificationChannel()

        val alarmOk = registerReceivers()
        recoverFromColdStart()       
        if (alarmOk) {
            scheduleNextWakeFromDb()     
        } else {
            Log.e(TAG, "闹钟接收器未注册 ⇒ 跳过排程（不排一个没人接的闹钟）")
            auditLog.log("wake_alarm_not_armed", "alarmReceiver 未注册，定时唤醒不可用")
        }
        startBrainPushStream()       
        startCallWatcher()           

        if (powerManager.isInteractive) {
            isScreenOn = true
            beginSession()
        }

        val batteryOk = batteryReceiver != null
        if (alarmOk && batteryOk) {
            Log.i(TAG, "安知唤醒系统已启动")
            auditLog.log("wake_system_start", "唤醒系统启动")
        } else if (alarmOk) {
            Log.w(TAG, "安知唤醒系统已启动，但电量接收器没挂上：低电量/充电唤醒时机不可用")
            auditLog.log("wake_system_start_degraded", "电量接收器未注册 ⇒ 电量类唤醒失效")
        } else {
            Log.e(TAG, "安知唤醒系统启动不完整：闹钟接收器没挂上，定时唤醒不会生效" +
                "（其他链路已起：脑侧推送、通话钩子）")
            auditLog.log("wake_system_start_degraded",
                "闹钟接收器未注册 ⇒ 定时唤醒失效" +
                    (if (batteryOk) "" else "；电量接收器也未注册"))
        }
    }

    /** 停止唤醒系统。 */
    fun stop() {
        running = false
        unregisterReceivers()
        cancelWakeAlarm()
        continuousUseJob?.cancel()
        continuousUseJob = null
        stopBrainPushStream()
        stopCallWatcher()
        pool.shutdown()
        Log.i(TAG, "安知唤醒系统已停止")
    }

    // ── 事件输入（由 AnzhiManagerService 喂入） ──

    /** 前台 App 切换时调用。 */
    fun onAppSwitched(packageName: String) {
        if (!running || packageName.isBlank()) return

        val now = System.currentTimeMillis()

        if (packageName == lastApp) return

        if (appSwitchWindowStart == 0L ||
            now - appSwitchWindowStart > APP_SWITCH_WINDOW_MS
        ) {
            appSwitchWindowStart = now
            currentAppSwitchCount = 0
        }

        currentAppSwitchCount++
        lastApp = packageName

        persist(KEY_APP_SWITCH_COUNT, currentAppSwitchCount.toString())
        persist(KEY_APP_SWITCH_WINDOW_START, appSwitchWindowStart.toString())
        persist(KEY_LAST_APP, packageName)

        Log.d(TAG, "App 切换: $packageName (#$currentAppSwitchCount)")

        if (currentAppSwitchCount >= APP_SWITCH_THRESHOLD) {
            Log.i(TAG, "检测到连切 $currentAppSwitchCount 个 App，触发事件唤醒")
            currentAppSwitchCount = 0  
            triggerWake(WakeReason.APP_SWITCHING, isEmergency = false)
        }
    }

    /** 屏幕亮起时调用（由 ManagerService 传入，或自行注册 SCREEN_ON 广播） */
    fun onScreenOn() {
        if (!running) return
        isScreenOn = true
        beginSession()
    }

    fun onScreenOff() {
        isScreenOn = false
        endSession()
    }

    /** 电量变化时调用。 */
    fun onBatteryChanged(level: Int, charging: Boolean) {
        if (!running) return

        if (charging || level > BATTERY_LOW_THRESHOLD) {
            lowBatteryWarned = false
            return
        }
        if (lowBatteryWarned) return
        lowBatteryWarned = true

        Log.w(TAG, "电量低至 $level%，触发紧急唤醒")
        triggerWake(WakeReason.BATTERY_LOW, isEmergency = true)
    }

    /** CPU 温度变化时调用。 */
    fun onCpuTempChanged(temp: Int) {
        if (!running) return

        if (!ThermalGuard.isPlausibleTempC(temp)) {
            Log.w(TAG, "忽略不可信的温度读数 $temp（合理范围 1..120°C）⇒ 不判过热")
            return
        }

        // 存下来给唤醒上下文用 —— 以前这个读数只用来判过热，安知从来不知道手机烫不烫。
        cpuTempC = temp

        if (temp >= CPU_OVERHEAT_THRESHOLD) {
            if (overheatWarned) return
            overheatWarned = true
            Log.w(TAG, "CPU 过热 ${temp}°C，触发紧急唤醒")
            triggerWake(WakeReason.CPU_OVERHEAT, isEmergency = true)
        } else {
            overheatWarned = false
        }
    }

    /** 热档位变化时调用（值是 PowerManager 的 THERMAL_STATUS_* 常量）。 */
    fun onThermalStatusChanged(status: Int) {
        if (!running) return

        if (status >= PowerManager.THERMAL_STATUS_SEVERE) {

            if (overheatWarned) return
            overheatWarned = true
            Log.w(TAG, "过热：热档位 $status ≥ SEVERE(${PowerManager.THERMAL_STATUS_SEVERE})，触发紧急唤醒")
            triggerWake(WakeReason.CPU_OVERHEAT, isEmergency = true)
        } else {
            overheatWarned = false
        }
    }

    /** 日程即将到时间时调用。 */
    fun onCalendarEventDue(title: String, timeMinutes: Int) {
        if (!running) return
        Log.i(TAG, "日程「$title」将在 ${timeMinutes}min 后开始，触发紧急唤醒")
        triggerWake(WakeReason.CALENDAR_EVENT, isEmergency = true)
    }

    /** Cami 跟安知聊天了 → 重置沉默冷却、清零连续沉默计数。 */
    fun onCamiChatted() = onCamiChattedAt(System.currentTimeMillis())

    /** 同上，但**由调用方给定时刻**（epoch 毫秒）。 */
    fun onCamiChattedAt(epochMs: Long) {
        persist(KEY_LAST_CHAT_TIME, epochMs.toString())
        persist(KEY_SILENCE_START, "0")
        persist(KEY_CONSECUTIVE_SILENCE, "0")
        persist(KEY_CAMI_DISMISSED, "false")
        Log.i(TAG, "沉默冷却已重置（last_chat_time := $epochMs）")
        auditLog.log("wake_silence_reset", "epoch=$epochMs")
    }

    /** 定时唤醒之前：问线上"她上次跟安知说话是什么时候"，据此校正本机那份冷却。 */
    suspend fun refreshSilenceFromOnline() = withContext(Dispatchers.IO) {

        try {
            refreshSilenceFromOnlineInner()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "问线上沉默时钟异常（本机那份不动）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private suspend fun refreshSilenceFromOnlineInner() {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.i(TAG, "线上沉默时钟没问：网关地址或令牌为空（本机那份不动）")
            return
        }
        val online = fetchOnlineSilence(base, token)
        if (online == null) {
            Log.w(TAG, "线上沉默时钟没问到 ⇒ 本机那份不动")
            return
        }
        // ── 以脑侧为准）：脑侧要说的话就在同一个响应里 ──
        val say = online.pendingText
        val spokeTs = get(KEY_BRAIN_SPOKE_TS, "0").toLongOrNull() ?: 0L
        if (!say.isNullOrBlank() && online.pendingTs > spokeTs) {
            persist(KEY_BRAIN_SPOKE_TS, online.pendingTs.toString())
            Log.i(TAG, "脑侧有话要说（ts=${online.pendingTs}，${say.length} 字）⇒ 按脑侧说")
            auditLog.log("wake_brain_say", "ts=${online.pendingTs} len=${say.length}")
            handleSpeakAction(say, isEmergency = false, voice = BRAIN_SPEAK_VOICE_TAG)
        }
        val silenceSeconds = online.silenceSeconds
        if (silenceSeconds == null) {
            Log.w(TAG, "线上没回 cami_silence_seconds（brain/网关版本旧？）⇒ 本机那份不动")
            return
        }

        val onlineMs = System.currentTimeMillis() - silenceSeconds * 1000L
        val localMs = get(KEY_LAST_CHAT_TIME, "0").toLongOrNull() ?: 0L
        when {

            localMs == 0L || onlineMs > localMs + 60_000L -> {
                Log.i(TAG, "线上：距她上次说话 ${silenceSeconds}s，比本机那份新" +
                        "（本机 last_chat_time=$localMs）⇒ 按线上清冷却")
                onCamiChattedAt(onlineMs)
            }

            else -> Log.d(TAG, "本机那份更近（线上距今 ${silenceSeconds}s），不动")
        }
    }

    /** 线上那口一次问回来的三样：她的沉默秒数、脑侧待说的话（text + ts）。 */
    private data class OnlineSilence(
        val silenceSeconds: Long?,
        val pendingText: String?,
        val pendingTs: Long,
    )

    /** GET 网关 `/api/brain/silence`（网关里那条**现成**转发 → brain 同一个口）。 */
    private fun fetchOnlineSilence(base: String, token: String): OnlineSilence? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/api/brain/silence")
            val why = mutableListOf<String>()

            val net = AnzhiVoiceOut.boundNetworkOrNull(context, why)
            conn = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn.apply {
                requestMethod = "GET"
                connectTimeout = SILENCE_FETCH_CONNECT_MS
                readTimeout = SILENCE_FETCH_READ_MS
                setRequestProperty("X-Anzhi-Token", token)
            }
            val code = conn.responseCode
            if (code != 200) {
                val detail = runCatching {
                    conn.errorStream?.readBytes()?.toString(Charsets.UTF_8)?.take(160)
                }.getOrNull() ?: ""
                Log.w(TAG, "问线上沉默时钟失败：HTTP $code $detail")
                return null
            }
            val body = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
            val json = JSONObject(body)

            val secs = if (json.isNull("cami_silence_seconds")) null
            else json.optLong("cami_silence_seconds", -1L).takeIf { it >= 0 }
            if (secs == null && !json.isNull("cami_silence_seconds")) {
                Log.w(TAG, "cami_silence_seconds 非法（${json.optLong("cami_silence_seconds", -1L)}）⇒ 本机那份不动")
            }
            val pm = json.optJSONObject("pending_message")
            val text = pm?.optString("text")?.takeIf { it.isNotBlank() }
            val ts = pm?.optLong("ts", 0L) ?: 0L
            OnlineSilence(secs, text, ts)
        } catch (e: Exception) {
            Log.w(TAG, "问线上沉默时钟异常：${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun startBrainPushStream() {
        if (brainPushJob?.isActive == true) return
        if (Settings.Secure.getInt(context.contentResolver, BRAIN_PUSH_KEY, 1) == 0) {
            Log.i(TAG, "网关广播旋钮 $BRAIN_PUSH_KEY=0 ⇒ 不连（脑侧的话只有网页能看到）")
            return
        }
        brainPushJob = scope.launch { brainPushLoop() }
    }

    // ── 网关 SSE（转调 wake/WakeBrainStream.kt） ──

    private val brainStream by lazy {
        WakeBrainStream(context, dbHelper, auditLog) { text ->
            handleSpeakAction(text, isEmergency = false, voice = BRAIN_SPEAK_VOICE_TAG)
        }
    }

    private fun stopBrainPushStream() {
        brainPushJob?.cancel()
        brainPushJob = null
        brainStream.disconnect()
    }

    private suspend fun brainPushLoop() = brainStream.loop()

    /** 一条短信进来了（真射频 or shell 测试通道）。 */
    fun onIncomingSms(from: String, body: String, fromShell: Boolean = false) {
        if (get(KEY_SMS_INGEST, "1") != "1") {
            Log.i(TAG, "短信入料开关为 0，这条丢弃（发送方 ${from.length} 字符、正文 ${body.length} 字符）")
            return
        }
        val now = System.currentTimeMillis()

        val smsStored = persistAll(
            listOf(
                KEY_LAST_SMS_FROM to from,
                KEY_LAST_SMS_BODY to body,
                KEY_LAST_SMS_AT to now.toString(),
            )
        )
        if (!smsStored) {
            Log.e(TAG, "短信三键没落全，整组回滚（这条不记账）：发送方 ${maskNumber(from)}，正文 ${body.length} 字符")
        }
        Log.i(TAG, "收到短信：发送方=${maskNumber(from)}，正文 ${body.length} 字符，" +
                "通道=${if (fromShell) "shell 测试注入" else "radio"}（正文不入日志）")
        auditLog.log("sms_received", "${if (fromShell) "test" else "radio"} len=${body.length}")

        // 信息板：在任何 return 之前先过一遍 —— 取件码/验证码都来自服务号，
        // 下面「非主人号码不唤醒」那一支会把它挡掉，所以不能放在后面。
        ingestToInfoBoard(body, now)

        val owner = get(KEY_SMS_OWNER, "").trim()

        val isOwner = owner.isNotEmpty() && normalizePhone(from) == normalizePhone(owner)
        if (!isOwner) {

            Log.i(TAG, "非主人号码（归一后 from=${maskNumber(normalizePhone(from))} " +
                    "owner=${maskNumber(normalizePhone(owner))}）⇒ 不唤醒")
            return
        }
        if (get(KEY_SMS_WAKE, "1") != "1") {
            Log.i(TAG, "主人号码的短信到了，但 sms_wake_on_owner=0 —— 只记账，不叫醒")
            return
        }
        triggerWake(WakeReason.SMS_FROM_OWNER, isEmergency = false)
    }

    /** 通知正文入板（短信走 [ingestToInfoBoard]，两者共用同一个解析器）。 */
    fun ingestBoardFromText(text: String) {
        ingestToInfoBoard(text, System.currentTimeMillis())
    }

    /**
     * 把信息板上非敏感的条目递到 VPS（/box/infoboard/ 那一页读它）。
     *
     * 验证码绝不在这里出现 —— [readLiveBoard] 传 includeSensitive=false。
     * 失败不影响本地：板子还在手机上，下一轮再传。
     */
    fun pushInfoBoardToVps(context: Context) {
        try {
            val board = readLiveBoard(includeSensitive = false)
            if (board.isEmpty()) return

            val base = VpsConfig.apiUrl(context)
            val token = VpsConfig.apiToken(context)
            if (base.isBlank() || token.isBlank()) {
                Log.d(TAG, "信息板没上行：网关地址或令牌为空")
                return
            }

            val items = JSONArray()
            board.forEach { items.put(it) }

            var conn: HttpURLConnection? = null
            try {
                val url = URL("${base.trimEnd('/')}/api/info_board")
                val why = mutableListOf<String>()
                val net = AnzhiVoiceOut.boundNetworkOrNull(context, why)
                val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn = c
                c.apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-Anzhi-Token", token)
                }
                val body = JSONObject().apply { put("items", items) }
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = c.responseCode
                if (code == 200) {
                    Log.i(TAG, "信息板已上行 ${items.length()} 条")
                } else {
                    Log.w(TAG, "信息板上行失败：HTTP $code")
                }
            } finally {
                conn?.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "信息板上行失败：${e.javaClass.simpleName} ${e.message}")
        }
    }

    /**
     * 把今天（或指定某天）的审计记录汇总递上去，给 `back` 记录页那一栏用。
     *
     * 递的是**已经脱敏过的**记录：`tool_call_type_text` 那条在写库时就把 `text` 换成了
     * 「••••（N 字符）」（见 `AnzhiManagerService.redactToolJson`），所以这里拿到的
     * 不会有密码框原文。上行前再按动作名兜一道 —— R13 这种边界不允许只靠一个守卫。
     *
     * `dayStart` 传当天 00:00 的毫秒时间戳；不传就是今天。
     * 空的一天不递（省得记录页上全是空格子）。
     */
    fun pushAuditToVps(context: Context, dayStart: Long = startOfToday()) {
        try {
            val rows = auditLog.getDay(dayStart)
            if (rows.isEmpty()) {
                Log.d(TAG, "审计没上行：这一天没有记录")
                return
            }

            val base = VpsConfig.apiUrl(context)
            val token = VpsConfig.apiToken(context)
            if (base.isBlank() || token.isBlank()) {
                Log.d(TAG, "审计没上行：网关地址或令牌为空")
                return
            }

            val items = JSONArray()
            var skipped = 0
            rows.forEach { row ->
                val action = row["action"] ?: ""
                // 第二道守卫：这些动作的载荷按设计就不该离开设备
                if (action.contains("type_text") || action.startsWith("tool_call_screencap")) {
                    skipped++
                    return@forEach
                }
                items.put(
                    JSONObject().apply {
                        put("ts", (row["ts"] ?: "0").toLongOrNull() ?: 0L)
                        put("action", action)
                        put("payload", row["payload"] ?: "")
                        put("result", row["result"] ?: "")
                    }
                )
            }
            if (items.length() == 0) {
                Log.d(TAG, "审计没上行：$skipped 条全是被排除的动作")
                return
            }

            var conn: HttpURLConnection? = null
            try {
                val url = URL("${base.trimEnd('/')}/api/audit_day")
                val why = mutableListOf<String>()
                val net = AnzhiVoiceOut.boundNetworkOrNull(context, why)
                val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn = c
                c.apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-Anzhi-Token", token)
                }
                val body = JSONObject().apply {
                    put("day_start", dayStart)
                    put("items", items)
                }
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = c.responseCode
                if (code == 200) {
                    Log.i(TAG, "审计已上行 ${items.length()} 条（跳过 $skipped 条敏感动作）")
                } else {
                    Log.w(TAG, "审计上行失败：HTTP $code")
                }
            } finally {
                conn?.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "审计上行失败：${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 今天 00:00 的毫秒时间戳（按本机时区）。 */

    // ==== 信息板 ====

    /**
     * 把一条短信拆成信息板条目。
     *
     * 验证码**只落本机**（sensitive=1），10 分钟自删，绝不进上行给 VPS 的那份；
     * 取件码/快递到达落板并参与上传。
     */
    private fun ingestToInfoBoard(body: String, eventTime: Long) {
        try {
            ingestBoardInto({ dbHelper.writableDatabase }, body, eventTime)
        } catch (e: Exception) {
            Log.w(TAG, "信息板入板失败: ${e.message}")
        }
    }

    /** 读信息板上还活着、她还没看过的条目。给唤醒上下文和 UI 共用。 */
    fun readLiveBoard(includeSensitive: Boolean = true): List<JSONObject> {
        return try {
            val db = dbHelper.writableDatabase
            purgeExpiredBoard(db)
            val now = System.currentTimeMillis().toString()
            val where = if (includeSensitive) {
                "expire_at > ? AND used = 0"
            } else {
                "expire_at > ? AND used = 0 AND sensitive = 0"
            }
            val out = ArrayList<JSONObject>()
            db.rawQuery(
                "SELECT kind, code, keyword, courier, station, note, event_at, expire_at, raw " +
                    "FROM info_board WHERE $where ORDER BY event_at DESC LIMIT 20",
                arrayOf(now)
            ).use { c ->
                while (c.moveToNext()) {
                    val obj = JSONObject()
                    obj.put("kind", c.getString(0))
                    obj.put("code", c.getString(1))
                    c.getString(2)?.let { obj.put("keyword", it) }
                    c.getString(3)?.let { obj.put("courier", it) }
                    c.getString(4)?.let { obj.put("station", it) }
                    c.getString(5)?.let { obj.put("note", it) }
                    obj.put("minutes_ago",
                        ((System.currentTimeMillis() - c.getLong(6)) / 60_000L).coerceAtLeast(0L))
                    obj.put("expires_in_min",
                        ((c.getLong(7) - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L))
                    // 上行给 VPS 那份要看这两个绝对时刻：VPS 拿 (kind, code, event_at) 去重、
                    // 按 expire_at 判过期。少一个，同一取件码每轮都插一条新的、过期时间被反复重置。
                    obj.put("event_at", c.getLong(6))
                    obj.put("expire_at", c.getLong(7))
                    c.getString(8)?.let { obj.put("raw", it) }
                    out.add(obj)
                }
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "读信息板失败: ${e.message}")
            emptyList()
        }
    }

    /** 她把某条用掉了（复制走）。验证码用完即删，其余标 used。 */
    fun markBoardUsed(kind: String, code: String): Boolean {
        return try {
            val db = dbHelper.writableDatabase
            if (kind == "verify") {
                val n = db.delete("info_board", "kind = ? AND code = ?", arrayOf(kind, code))
                Log.i(TAG, "信息板：验证码已用，条删除 $n 条")
                n > 0
            } else {
                val values = ContentValues().apply { put("used", 1) }
                val n = db.update(
                    "info_board", values, "kind = ? AND code = ?", arrayOf(kind, code)
                )
                Log.i(TAG, "信息板：标为已用 $n 条")
                n > 0
            }
        } catch (e: Exception) {
            Log.w(TAG, "标记信息板条目失败: ${e.message}")
            false
        }
    }

    /** Cami 划掉了安知的卡片/唤醒通知。 */
    fun onCamiDismissedCard() {
        persist(KEY_CAMI_DISMISSED, "true")
        val consecutive =
            (get(KEY_CONSECUTIVE_SILENCE, "0").toIntOrNull() ?: 0) + 1
        persist(KEY_CONSECUTIVE_SILENCE, consecutive.toString())
        Log.d(TAG, "Cami 划掉卡片，连续沉默: $consecutive")
        auditLog.log("wake_card_dismissed", "consecutive=$consecutive")
    }

    // ── 唤醒流程 ──

    /** 构建唤醒上下文 JSON。 */
    fun buildWakeContext(
        time: String = currentTimeString(),
        dayOfWeek: String = currentDayOfWeek(),
        minutesSinceLastChat: Long = computeMinutesSinceLastChat(),
        location: String = com.anzhi.os.hardware.AnzhiLocationProbe.describe(),
        foregroundApp: String = lastApp,
        screenOn: Boolean = isScreenOn,
        battery: Int = currentBatteryPercent(),
        todayLog: List<String> = emptyList(),
        weatherCondition: String = "",
        weatherTemp: Int = 0,
        calendarEvents: List<Pair<String, String>> = emptyList(),  
        moodScore: Double? = null,
        moodLabel: String? = null,
        memoryHits: List<String> = emptyList(),
        isEmergency: Boolean = false
    ): JSONObject {
        val camiDismissed = get(KEY_CAMI_DISMISSED, "false").toBoolean()
        val consecutiveSilence =
            get(KEY_CONSECUTIVE_SILENCE, "0").toIntOrNull() ?: 0

        val obj = JSONObject()
        obj.put("action", "wake")
        obj.put("reminder",
            buildReminderText(isEmergency, camiDismissed, consecutiveSilence))

        val ctx = JSONObject()
        ctx.put("time", timeWithSilence(time, minutesSinceLastChat))
        ctx.put("day", dayOfWeek)
        ctx.put("minutes_since_last_chat", minutesSinceLastChat)
        ctx.put("location", location)
        ctx.put("current_device", "phone")

        if (moodScore != null) {
            val mood = JSONObject()
            mood.put("score", moodScore)
            mood.put("label", moodLabel ?: "未标注")
            ctx.put("mood", mood)
        } else {
            // 她说过「记一下心情」，那条一直只是落库、从来没有回到上下文里 ——
            // 记了不用等于没记。这里带最近一条，太旧的（超过 12 小时）就不带了
            com.anzhi.os.action.AnzhiLocalStore.of(context).latestMood()?.let { m ->
                val ageMs = System.currentTimeMillis() - m.optLong("at", 0L)
                if (ageMs in 0..(12 * 3600_000L)) {
                    val mood = JSONObject()
                    mood.put("score", m.optInt("score", 0))
                    mood.put("label", m.optString("label", "未标注"))
                    mood.put("hours_ago", (ageMs / 3600_000L).toInt())
                    if (m.optString("note").isNotEmpty()) {
                        mood.put("note", m.optString("note"))
                    }
                    ctx.put("mood", mood)
                }
            }
        }

        val cami = JSONObject()
        cami.put("foreground_app", foregroundApp)
        cami.put("screen_on", screenOn)

        if (battery >= 0) cami.put("battery", battery) else cami.put("battery", "未知")
        ctx.put("cami", cami)

        val logArr = JSONArray()
        todayLog.forEach { logArr.put(it) }
        ctx.put("today_log", logArr)

        val smsAt = get(KEY_LAST_SMS_AT, "0").toLongOrNull() ?: 0L
        val smsRelayedAt = get(KEY_SMS_RELAYED_AT, "0").toLongOrNull() ?: 0L
        if (smsAt > smsRelayedAt) {
            val sms = JSONObject()
            sms.put("from", get(KEY_LAST_SMS_FROM, ""))
            sms.put("body", get(KEY_LAST_SMS_BODY, ""))
            sms.put("minutes_ago",
                ((System.currentTimeMillis() - smsAt) / 60_000L).coerceAtLeast(0L))
            ctx.put("incoming_sms", sms)

            val relayedOk = persist(KEY_SMS_RELAYED_AT, smsAt.toString())
            val fromLen = sms.optString("from").length
            val bodyLen = sms.optString("body").length
            if (relayedOk) {
                Log.i(TAG, "本轮上下文带上一条未念过的短信（发送方 $fromLen 字符、正文 $bodyLen 字符）")
            } else {
                Log.e(TAG, "短信已带上但这轮去重标记没落盘 ⇒ 下一轮可能重复念同一条")
            }
        }

        // 信息板：还活着、还没用掉的取件码/快递到达。
        // ⚠️ 这份 ctx 会上行给 VPS ⇒ 验证码（sensitive=1）必须排除在外，
        // 它只活在手机本地、只给她点复制按钮用。
        val board = readLiveBoard(includeSensitive = false)
        if (board.isNotEmpty()) {
            val arr = JSONArray()
            board.forEach { arr.put(it) }
            ctx.put("info_board", arr)
            Log.i(TAG, "本轮上下文带上信息板 ${board.size} 条（验证码不在此列）")
            // 顺手也递一份上 VPS，/box/infoboard/ 那页读它。
            // 走 pool —— buildWakeContext 是同步的，别让网络卡住唤醒。
            runCatching { pool.execute { pushInfoBoardToVps(context) } }
        }

        if (weatherCondition.isNotBlank()) {
            val w = JSONObject()
            w.put("condition", weatherCondition)
            w.put("temp", weatherTemp)
            ctx.put("weather", w)
        }

        // 调用方给了就用调用方的；没给就从本机日历现读未来 3 小时。
        // 这段以前永远是空列表 —— 参数有、生产者没有，「日程」那一栏从来没被填过。
        val calEvents = if (calendarEvents.isNotEmpty()) {
            calendarEvents
        } else {
            runCatching {
                com.anzhi.os.dashboard.DashboardFeeds.upcomingForWake(context)
            }.getOrElse { e ->
                Log.w(TAG, "日历没读到（本轮上下文不带日程）: ${e.javaClass.simpleName}")
                emptyList()
            }
        }

        if (calEvents.isNotEmpty()) {
            val calArr = JSONArray()
            calEvents.forEach { (title, calTime) ->
                val ev = JSONObject()
                ev.put("title", title)
                ev.put("time", calTime)
                calArr.put(ev)
            }
            ctx.put("calendar", calArr)
            Log.i(TAG, "本轮上下文带上日程 ${calEvents.size} 条")
        }

        if (memoryHits.isNotEmpty()) {
            val memArr = JSONArray()
            memoryHits.forEach { memArr.put(it) }
            ctx.put("memory_hits", memArr)
        }

        // 硬件：这几样一直有，以前一样都没进过她的上下文（PLAN 第四节）。
        // 缺哪个就不放哪个 —— 宁可她看不见，也不给她一个编出来的读数。
        buildHardwareContext()?.let { ctx.put("hardware", it) }

        // 审计按天递一份上 VPS，`back` 记录页那一栏读它（PLAN 第七节）。
        // 走 pool 且用 runCatching 兜着 —— 记录递不上去不该拖垮这一轮唤醒。
        // 一天只递一次：同一轮里反复唤醒不重复推。
        val todayStart = startOfToday()
        if (lastAuditPushDay != todayStart) {
            lastAuditPushDay = todayStart
            runCatching { pool.execute { pushAuditToVps(context, todayStart) } }
        }

        // 本机攒着的便签：`note` 动作落地时可能没网，那些条目一直躺在本地库里没人送。
        // 同样走 pool，递不上去下次唤醒还带（pendingPush 的条件是 pushed = 0）。
        runCatching {
            pool.execute {
                com.anzhi.os.action.AnzhiLocalPush.pushPending(context)
            }
        }

        ctx.put("cami_dismissed_last", camiDismissed)
        ctx.put("consecutive_silence_count", consecutiveSilence)
        ctx.put("is_emergency", isEmergency)

        obj.put("context", ctx)
        obj.put("note",
            "speak 不是推送通知——你说的话会渲染到仪表盘卡片上，" +
            "Cami 看到卡片点进来才能跟你聊。你不能直接弹通知栏。"
        )

        return obj
    }

    // ── 硬件读数（转调 wake/WakeContext.kt） ──

    private fun buildHardwareContext(): JSONObject? = probe.snapshot(cpuTempC)

    private fun currentBatteryPercent(): Int = probe.currentBatteryPercent()

    /** 安知回复后调用——解析 actions、处理 speak、安排下次唤醒。 */
    fun onWakeResponse(
        responseJson: JSONObject,
        onNonSpeakAction: ((action: JSONObject) -> Unit)? = null
    ) {
        val now = System.currentTimeMillis()

        persist(KEY_LAST_WAKE_TIME, now.toString())
        persist(KEY_CAMI_DISMISSED, "false")

        val actions = responseJson.optJSONArray("actions")
        val nextWakeMinutes = responseJson.optInt(
            "next_wake_minutes", DEFAULT_NEXT_WAKE_MINUTES
        )
        val why = responseJson.optString("why", "")

        Log.i(TAG, "安知唤醒响应: actions=${actions?.length() ?: 0}, " +
                "next=${nextWakeMinutes}min, why=${why.take(100)}")
        auditLog.log("wake_response",
            "actions=${actions?.length() ?: 0} " +
            "next=${nextWakeMinutes}min why=${why.take(100)}")

        try {
            if (actions != null) {
                for (i in 0 until actions.length()) {

                    val action = actions.optJSONObject(i)
                    if (action == null) {
                        Log.w(TAG, "actions[$i] 不是对象，跳过（其余照常）")
                        continue
                    }
                    val type = action.optString("type", "")
                    val text = action.optString("text", "")

                    when (type) {
                        "speak" -> {
                            val isEmergency = responseJson.optBoolean(
                                "is_emergency", false
                            )
                            handleSpeakAction(text, isEmergency, action.optString("voice", ""))
                        }
                        else -> {

                            Log.d(TAG, "非 speak action: $type → 交给执行端")

                            try {
                                onNonSpeakAction?.invoke(action)
                            } catch (e: Exception) {
                                Log.w(TAG, "非 speak action 回调失败（继续处理其余）: " +
                                    "${e.javaClass.simpleName} ${e.message}")
                            }
                        }
                    }
                }
            }

            if (actions == null || actions.length() == 0) {
                Log.d(TAG, "安知无 action (why=$why)，安排下次定时唤醒")
            }

            scheduleNextWake(nextWakeMinutes)
        } catch (e: Exception) {
            Log.e(TAG, "唤醒响应处理异常: ${e::class.java.simpleName}: ${e.message}" +
                " ⇒ 仍要排下次唤醒，否则以后再也不醒")
            try {
                scheduleNextWake(DEFAULT_NEXT_WAKE_MINUTES)
            } catch (e2: Exception) {

                Log.e(TAG, "连排下次唤醒都失败了（心跳可能已断）: " +
                    "${e2::class.java.simpleName}: ${e2.message}", e2)
                auditLog.log("wake_schedule_failed",
                    "cause=${e2::class.java.simpleName} msg=${e2.message?.take(160)}")
                try {
                    armWakeAlarm(DEFAULT_NEXT_WAKE_MINUTES)
                    Log.w(TAG, "已用 armWakeAlarm 兜底排上 ${DEFAULT_NEXT_WAKE_MINUTES}min 后的唤醒")
                } catch (e3: Exception) {
                    Log.e(TAG, "兜底排程也失败，本轮之后不会再自动唤醒: " +
                        "${e3::class.java.simpleName}: ${e3.message}", e3)
                    auditLog.log("wake_heartbeat_dead",
                        "cause=${e3::class.java.simpleName} msg=${e3.message?.take(160)}")
                }
            }
        } finally {

            wakingLock.compareAndSet(true, false)
        }
    }

    /** 手动触发唤醒（紧急/调试用）。 */
    fun triggerWake(reason: WakeReason, isEmergency: Boolean) {
        if (!running) {
            Log.w(TAG, "唤醒系统未运行，忽略触发 (reason=$reason)")
            return
        }

        if (!wakingLock.compareAndSet(false, true)) {
            Log.d(TAG, "已在唤醒流程中，跳过重复触发 (reason=$reason)")
            keepHeartbeatAlive("已在唤醒流程中")
            return
        }

        if (!isEmergency && reason != WakeReason.MANUAL_TEST && isInSilenceCooldown()) {

            Log.i(TAG, "处于沉默冷却期，跳过非紧急唤醒 (reason=$reason, " +
                    "距上次聊天=${minutesSinceKey(KEY_LAST_CHAT_TIME)}min, " +
                    "冷却起点在${minutesSinceKey(KEY_SILENCE_START)}min 前)")
            wakingLock.compareAndSet(true, false)
            keepHeartbeatAlive("沉默冷却期")
            return
        }

        Log.i(TAG, "触发唤醒: reason=$reason, emergency=$isEmergency")
        auditLog.log("wake_triggered", "reason=$reason emergency=$isEmergency")

        val cb = onWakeTriggered
        if (cb == null) {
            Log.w(TAG, "onWakeTriggered 没接上，这一轮没有人会处理唤醒 ⇒ 归还唤醒锁")
            releaseWakeLock("onWakeTriggered=null")
            keepHeartbeatAlive("onWakeTriggered 没接上")
            return
        }
        val context = try {
            buildWakeContext(isEmergency = isEmergency)
        } catch (e: Exception) {
            Log.e(TAG, "组装唤醒上下文失败: ${e.javaClass.simpleName}: ${e.message}" +
                " ⇒ 归还唤醒锁，否则以后再也不醒")
            releaseWakeLock("buildWakeContext 抛异常")
            keepHeartbeatAlive("组装唤醒上下文失败")
            return
        }
        context.put("wake_reason", reason.name)

        try {
            cb.invoke(context)
        } catch (e: Exception) {
            Log.e(TAG, "唤醒回调抛异常: ${e.javaClass.simpleName}: ${e.message} ⇒ 归还唤醒锁")
            releaseWakeLock("onWakeTriggered 抛异常")
            keepHeartbeatAlive("唤醒回调抛异常")
        }
    }

    // ── 内部：定时器 ──

    /** 安排下次唤醒。 */
    // ── 定时器（转调 wake/WakeSchedule.kt） ──

    private fun scheduleNextWake(delayMinutes: Int) = scheduler.scheduleNextWake(delayMinutes)

    private fun knobIntervalMinutesOrNull(): Int? = scheduler.knobIntervalMinutesOrNull()

    private fun armWakeAlarm(delayMinutes: Int) = scheduler.armWakeAlarm(delayMinutes)

    private fun cancelWakeAlarm() = scheduler.cancelWakeAlarm()

    private fun scheduleNextWakeFromDb() = scheduler.scheduleNextWakeFromDb()

    private fun keepHeartbeatAlive(why: String) = scheduler.keepHeartbeatAlive(why)

    private fun minutesSinceKey(key: String): Long = scheduler.minutesSinceKey(key)

    // ── 内部：沉默冷却（转调 wake/WakeSilence.kt） ──

    private fun isInSilenceCooldown(): Boolean = dbHelper.isInSilenceCooldown(auditLog)

    private fun maybeStartSilenceCooldown() {
        dbHelper.maybeStartSilenceCooldown(auditLog)
    }

    // ── 内部：speak action 处理 ──

    /**
     * 处理安知的 speak action。
     *
     * `ask_user` 也走这里 —— 她要问一句，做法就是把这句当成一次开口：
     * 通知栏弹出来、锁屏亮、点一下进聊天。她那句话本身就是通知内容，
     * 不用另造一个问答界面。
     */
    fun handleSpeakAction(text: String, isEmergency: Boolean, voice: String = "") {
        Log.i(TAG, "安知 speak: ${text.take(100)} (紧急=$isEmergency${if (voice.isBlank()) "" else ", voice=$voice"})")
        auditLog.log("wake_speak", text.take(200))

        try {
            val lockScreen = AnzhiLockScreenBridge.getInstance(context)
            lockScreen.setPersistentMessage(text)
            lockScreen.showTransient(text)
        } catch (e: Exception) {
            Log.w(TAG, "锁屏桥接调用失败（非致命）: ${e.message}")
        }

        try {
            showWakeNotification(text, isEmergency)
        } catch (e: Exception) {
            Log.w(TAG, "唤醒通知失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
        }

        try {
            onSpeakRequested?.invoke(text, isEmergency)
        } catch (e: Exception) {
            Log.w(TAG, "仪表盘卡片回调失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
        }

        try {
            AnzhiVoiceOut.requestSpeak(context, text, voice)
        } catch (e: Exception) {
            Log.w(TAG, "发声投递失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 显示唤醒通知。 */
    private fun showWakeNotification(text: String, isEmergency: Boolean) {
        val intent = Intent().apply {
            setClassName(context.packageName, chatActivityClassName)
            putExtra(EXTRA_FROM_WAKE, true)
            putExtra(EXTRA_WAKE_TEXT, text)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val priority = if (isEmergency) {
            Notification.PRIORITY_HIGH
        } else {
            Notification.PRIORITY_DEFAULT
        }

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, WAKE_CHANNEL_ID)
                .setContentTitle("安知")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(priority)
                .setCategory(
                    if (isEmergency) Notification.CATEGORY_ALARM
                    else Notification.CATEGORY_RECOMMENDATION
                )
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
                .setContentTitle("安知")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
                .setPriority(priority)
                .build()
        }

        notificationManager.notify(WAKE_NOTIFICATION_ID, notification)
    }

    // ── 内部：Session 跟踪（连续使用检测） ──

    /** 开始新的使用会话（屏幕亮起时）。 */
    private fun beginSession() {
        sessionStartTime = System.currentTimeMillis()
        continuousUseWarned = false
        persist(KEY_SESSION_START_TIME, sessionStartTime.toString())

        continuousUseJob?.cancel()

        continuousUseJob = scope.launch(Dispatchers.IO) {
            while (isActive && running && isScreenOn) {
                delay(CONTINUOUS_USE_CHECK_INTERVAL_MS)

                try {
                    checkContinuousUse()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "连续使用检查失败（下轮继续）: ${e.javaClass.simpleName} ${e.message}")
                }
            }
        }
    }

    private fun endSession() {
        sessionStartTime = 0L
        continuousUseJob?.cancel()
        continuousUseJob = null
    }

    private suspend fun checkContinuousUse() {
        val startTime =
            get(KEY_SESSION_START_TIME, "0").toLongOrNull() ?: return
        if (startTime == 0L) return

        val elapsedMinutes = (System.currentTimeMillis() - startTime) / 60_000L
        if (elapsedMinutes < CONTINUOUS_USE_THRESHOLD_MIN) {
            continuousUseWarned = false
            return
        }

        if (continuousUseWarned) return
        continuousUseWarned = true

        Log.i(TAG, "连续使用 ${elapsedMinutes}min ≥ " +
                "${CONTINUOUS_USE_THRESHOLD_MIN}min，触发事件唤醒")
        withContext(Dispatchers.Main) {
            triggerWake(WakeReason.CONTINUOUS_USE, isEmergency = false)
        }
    }

    // ── 内部：冷启动恢复 ──

    /** BOOT_COMPLETED / start 时调用——检查冷启动真空期。 */
    private fun recoverFromColdStart() {
        try {
            val lastWakeTime =
                get(KEY_LAST_WAKE_TIME, "0").toLongOrNull() ?: 0L
            val nextWakeMinutes = knobIntervalMinutesOrNull()
                ?: (get(KEY_NEXT_WAKE_MINUTES, "0").toIntOrNull() ?: 0)

            if (lastWakeTime == 0L || nextWakeMinutes == 0) {
                Log.i(TAG, "冷启动恢复：无历史唤醒记录（首次开机或 DB 为空）")
                return
            }

            val now = System.currentTimeMillis()
            val elapsedMinutes = (now - lastWakeTime) / 60_000L

            if (elapsedMinutes >= nextWakeMinutes) {
                Log.w(TAG, "冷启动恢复：已错过唤醒 " +
                        "(${elapsedMinutes}min > ${nextWakeMinutes}min)，" +
                        "${COLD_START_WAKE_DELAY_MS}ms 后补唤醒")
                auditLog.log("wake_cold_start_recovery",
                    "missed=${elapsedMinutes}min")

                scope.launch {
                    delay(COLD_START_WAKE_DELAY_MS)  
                    try {
                        triggerWake(WakeReason.COLD_START_RECOVERY,
                            isEmergency = false)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "冷启动补唤醒失败: ${e.javaClass.simpleName} ${e.message}")
                        auditLog.log("wake_cold_start_trigger_failed", "${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            } else {
                val remaining = nextWakeMinutes - elapsedMinutes.toInt()
                Log.i(TAG, "冷启动恢复：距下次唤醒还有 ${remaining}min，恢复倒计时")

            }
        } catch (e: Exception) {

            Log.e(TAG, "冷启动恢复异常（非致命）: ${e.message}", e)
            auditLog.log("wake_cold_start_error",
                e.message?.take(200) ?: "unknown")
        }
    }

    // ── 内部：BroadcastReceiver ──

    /** 闹钟能排、广播没人接，等于安知永远不会自己醒 */
    private fun registerReceivers(): Boolean {
        var alarmOk = false

        val alarm = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == ACTION_WAKE_ALARM) {
                    Log.i(TAG, "AlarmManager 定时器触发")
                    scope.launch {

                        try {
                            refreshSilenceFromOnline()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "问线上沉默时钟失败（按本机那份继续）: ${e.javaClass.simpleName} ${e.message}")
                        }
                        triggerWake(WakeReason.SCHEDULED,
                            isEmergency = false)
                    }
                }
            }
        }
        try {
            context.registerReceiver(
                alarm,
                IntentFilter(ACTION_WAKE_ALARM),
                Context.RECEIVER_NOT_EXPORTED
            )
            alarmReceiver = alarm
            alarmOk = true
        } catch (e: Exception) {
            Log.e(TAG, "注册唤醒闹钟接收器失败: ${e.javaClass.simpleName} ${e.message}")
            auditLog.log("wake_alarm_receiver_register_failed", "${e.javaClass.simpleName}: ${e.message}")
        }

        val battery = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    val level = intent.getIntExtra(
                        BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(
                        BatteryManager.EXTRA_SCALE, 100)
                    val status = intent.getIntExtra(
                        BatteryManager.EXTRA_STATUS, -1)

                    if (level >= 0 && scale > 0) {
                        val pct = level * 100 / scale
                        val charging =
                            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                            status == BatteryManager.BATTERY_STATUS_FULL

                        try {
                            onBatteryChanged(pct, charging)
                        } catch (e: Exception) {
                            Log.w(TAG, "电量回调失败（不影响下一次广播）: ${e.javaClass.simpleName} ${e.message}")
                        }
                    }
                }
            }
        }
        try {
            context.registerReceiver(
                battery,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            batteryReceiver = battery
        } catch (e: Exception) {
            Log.e(TAG, "注册电量接收器失败，低电量/充电这条唤醒时机不可用: ${e.javaClass.simpleName} ${e.message}")
            auditLog.log("wake_battery_receiver_register_failed", "${e.javaClass.simpleName}: ${e.message}")
        }
        return alarmOk
    }

    private fun unregisterReceivers() {
        try {
            alarmReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Exception) {}
        alarmReceiver = null

        try {
            batteryReceiver?.let { context.unregisterReceiver(it) }
        } catch (_: Exception) {}
        batteryReceiver = null
    }

    // ── 内部：通知频道 ──

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val wantVibrate = try {
                Settings.Secure.getInt(context.contentResolver, VIBRATE_KEY, VIBRATE_DEFAULT) != 0
            } catch (e: Exception) {
                Log.w(TAG, "读不到旋钮 $VIBRATE_KEY，按默认 $VIBRATE_DEFAULT 处理: ${e.message}")
                VIBRATE_DEFAULT != 0
            }

            val existing = notificationManager.getNotificationChannel(WAKE_CHANNEL_ID)
            if (existing != null && existing.shouldVibrate() != wantVibrate) {
                Log.i(TAG, "唤醒渠道震动状态要变 ${existing.shouldVibrate()} → $wantVibrate，先删后建（渠道属性只在创建时听得从）")
                notificationManager.deleteNotificationChannel(WAKE_CHANNEL_ID)
            }
            val channel = NotificationChannel(
                WAKE_CHANNEL_ID,
                WAKE_CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "安知的主动消息和提醒（对话邀请）"
                setShowBadge(true)
                enableVibration(wantVibrate)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    // ── 内部：持久化（转调 wake/WakePersist.kt） ──

    private fun persist(key: String, value: String): Boolean = dbHelper.persist(key, value)

    private fun persistAll(pairs: List<Pair<String, String>>): Boolean = dbHelper.persistAll(pairs)

    private fun get(key: String, default: String): String = dbHelper.get(key, default)

    private fun restoreState() {
        val restored = dbHelper.restoreState()
        currentAppSwitchCount = restored.appSwitchCount
        appSwitchWindowStart = restored.appSwitchWindowStart
        sessionStartTime = restored.sessionStartTime
        lastApp = restored.lastApp
    }

    private fun computeMinutesSinceLastChat(): Long = dbHelper.computeMinutesSinceLastChat()

    // ── 内部：辅助方法 ──

    private fun buildReminderText(
        isEmergency: Boolean,
        camiDismissed: Boolean,
        consecutiveSilence: Int
    ): String {
        val sb = StringBuilder()
        sb.append("安知，你可以选择是否给 Cami 发消息。" +
                  "看看她的状态，你自己决定。")

        if (isEmergency) {
            sb.append("（这是紧急情况——无需遵守沉默冷却，请立即判断是否需要行动。）")
        }

        if (camiDismissed) {
            sb.append(" 上次你的消息被 Cami 划掉了，她可能当时不想被打扰。")
        }

        if (consecutiveSilence > 1) {
            sb.append(" Cami 已经连续 $consecutiveSilence 次没有回应了，" +
                      "她可能很忙或在休息。")
        }

        return sb.toString()
    }

    private fun currentTimeString(): String {
        val cal = Calendar.getInstance()
        return "${cal.get(Calendar.HOUR_OF_DAY)}:" +
               String.format(java.util.Locale.US, "%02d", cal.get(Calendar.MINUTE))
    }

    private fun currentDayOfWeek(): String {
        val days = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        return days[Calendar.getInstance().get(Calendar.DAY_OF_WEEK) - 1]
    }

    /** 格式化 AlarmManager 触发时间为人可读的 HH:MM */
    private fun formatEta(elapsedRealtimeMs: Long): String {

        val cal = Calendar.getInstance()
        cal.timeInMillis = cal.timeInMillis + (elapsedRealtimeMs - SystemClock.elapsedRealtime())
        return "${cal.get(Calendar.HOUR_OF_DAY)}:" +
               String.format(java.util.Locale.US, "%02d", cal.get(Calendar.MINUTE))
    }

    // ── 枚举 ──

    enum class WakeReason {
        /** 定时器到期 */
        SCHEDULED,
        /** Cami 连续切换了 ≥5 个 App */
        APP_SWITCHING,
        /** Cami 连续使用手机超过 2 小时 */
        CONTINUOUS_USE,
        /** 电量低于 15%（紧急） */
        BATTERY_LOW,
        /** CPU 过热（紧急） */
        CPU_OVERHEAT,
        /** 日程即将开始（紧急） */
        CALENDAR_EVENT,
        /** 冷启动恢复——上次关机前设定的唤醒被错过了 */
        COLD_START_RECOVERY,
        /** 主人号码发来的短信到了（SIM 轨，。 */
        SMS_FROM_OWNER,
        /** 测试通道："我批准你写测试的脚本手动触发"）。 */
        MANUAL_TEST
    }

    /** 通话状态监听 ——加，P1 需要它才知道"什么时候该录、什么时候该收尾"。 */
    private var callStateCallback: android.telephony.TelephonyCallback? = null
    /** 精确通话态那条独立的 callback。 */
    private var preciseCallCallback: android.telephony.TelephonyCallback? = null
    /** 上一轮的通话状态（判"从通话中变成空闲"那一下 = 一通电话结束）。 */
    private var lastCallState: Int = android.telephony.TelephonyManager.CALL_STATE_IDLE
    /** 这通电话的开始时刻（写摘要时要报时长）。 */
    private var callStartedAt: Long = 0L
    /** 通话中攒下来的「听」结果（一句一条）。 */
    private val callTranscript: MutableList<String> =
        java.util.Collections.synchronizedList(mutableListOf<String>())
    /** 通话中"反复听"的那条后台线程。 */
    private var callListenThread: Thread? = null
    @Volatile private var callListening: Boolean = false

    private fun startCallWatcher() {
        if (callStateCallback != null) return
        val tm = context.getSystemService(android.telephony.TelephonyManager::class.java)
        if (tm == null) {
            Log.w(TAG, "通话监听没起来：拿不到 TelephonyManager")
            return
        }
        val cb = object : android.telephony.TelephonyCallback(),
            android.telephony.TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onCallState(state)
            }
        }
        try {
            tm.registerTelephonyCallback(context.mainExecutor, cb)
            callStateCallback = cb
            Log.i(TAG, "通话监听已挂上（判据：CALL_STATE_OFFHOOK=通话中，回 IDLE=这通结束）")
        } catch (e: SecurityException) {
            Log.w(TAG, "通话监听没挂上：缺 READ_PHONE_STATE（${e.message}）")
        } catch (e: Exception) {
            Log.w(TAG, "通话监听没挂上：${e.javaClass.simpleName} ${e.message}")
        }
        registerPreciseCallWatcher(tm)
    }

    /** 精确通话状态监听—— 只有它分得出"拨号中"和"真接通了"。 */
    private fun registerPreciseCallWatcher(tm: android.telephony.TelephonyManager) {
        if (preciseCallCallback != null) return
        val pcb = object : android.telephony.TelephonyCallback(),
            android.telephony.TelephonyCallback.PreciseCallStateListener {
            override fun onPreciseCallStateChanged(
                callState: android.telephony.PreciseCallState
            ) {

                val fg = callState.foregroundCallState
                AnzhiVoiceOut.callPreciseState =
                    if (fg == android.telephony.PreciseCallState.PRECISE_CALL_STATE_ACTIVE) 1 else -1
                Log.i(TAG, "精确通话态: $fg ⇒ 能不能说=${AnzhiVoiceOut.callReadyForUplink()}")
            }
        }
        try {
            tm.registerTelephonyCallback(context.mainExecutor, pcb)
            preciseCallCallback = pcb
            Log.i(TAG, "精确通话态已挂上（判据 ACTIVE ⇒ 才允许往通话上行说话）")
        } catch (e: SecurityException) {
            AnzhiVoiceOut.callPreciseState = 0
            Log.i(TAG, "精确通话态挂不上：缺 READ_PRECISE_PHONE_STATE（预期，覆盖安装拿不到）" +
                    "⇒ 「说」退回粗判据")
        } catch (e: Exception) {
            AnzhiVoiceOut.callPreciseState = 0
            Log.i(TAG, "精确通话态挂不上：${e.javaClass.simpleName} ${e.message} ⇒ 退回粗判据")
        }
    }

    private fun stopCallWatcher() {

        val cb = callStateCallback
        if (cb != null) {
            runCatching {
                context.getSystemService(android.telephony.TelephonyManager::class.java)
                    ?.unregisterTelephonyCallback(cb)
            }
            callStateCallback = null
        }
        val pcb = preciseCallCallback
        if (pcb != null) {
            runCatching {
                context.getSystemService(android.telephony.TelephonyManager::class.java)
                    ?.unregisterTelephonyCallback(pcb)
            }
            preciseCallCallback = null
        }
        AnzhiVoiceOut.callPreciseState = 0
    }

    /** 通话状态真的变了才会走到这儿。 */
    private fun onCallState(state: Int) {
        val name = when (state) {
            android.telephony.TelephonyManager.CALL_STATE_IDLE -> "IDLE"
            android.telephony.TelephonyManager.CALL_STATE_RINGING -> "RINGING"
            android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK（通话中）"
            else -> "未知($state)"
        }
        when (state) {
            android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> {
                if (lastCallState != android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) {
                    callStartedAt = System.currentTimeMillis()
                    Log.i(TAG, "通话状态: $name")
                    auditLog.log("call_state_offhook", "开始=${callStartedAt / 1000}")
                    startCallListening()

                    callTranscript.clear()
                    AnzhiVoiceOut.takeCallSpoken()
                }
            }
            android.telephony.TelephonyManager.CALL_STATE_IDLE -> {
                if (lastCallState == android.telephony.TelephonyManager.CALL_STATE_OFFHOOK) {
                    val secs = if (callStartedAt > 0) (System.currentTimeMillis() - callStartedAt) / 1000 else 0
                    Log.i(TAG, "通话状态: $name（这通结束，历时 ${secs}s）")
                    auditLog.log("call_state_idle", "历时=${secs}s")

                    stopCallListening()
                    awaitListenThread()
                    val lines = callTranscript.toList()
                    AnzhiVoiceOut.reportCallSummary(
                        context, lines, AnzhiVoiceOut.takeCallSpoken(), secs
                    )
                    callStartedAt = 0L
                }
            }
            else -> Log.i(TAG, "通话状态: $name")
        }
        lastCallState = state
    }

    /** 通话中反复「听」：每录一段就送去 ASR，攒成 transcript。 */
    private fun startCallListening() {
        if (callListening) return
        callListening = true

        val t = Thread({
            try {
                var round = 0
                while (callListening && round < 300) {          
                    round++
                    val text = AnzhiVoiceOut.listenFromCall(context, maxSeconds = 20)
                    if (text == null) {

                        Log.i(TAG, "通话监听停止：第 $round 段没拿到文字（权限/环境原因，不重试）")
                        break
                    }
                    callTranscript.add(text)
                    Log.i(TAG, "通话监听第 $round 段：\"${text.take(60)}\"")
                }
            } catch (e: Exception) {
                Log.w(TAG, "通话监听线程异常退出: ${e.javaClass.simpleName} ${e.message}")
            } finally {

                callListening = false
            }
        }, "anzhi-call-listen")
        t.isDaemon = true
        callListenThread = t
        t.start()
    }

    private fun stopCallListening() {
        callListening = false

    }

    /** 等灌音线程把手上的活儿收尾加）。 */
    private fun awaitListenThread(timeoutMs: Long = 25_000L) {
        val t = callListenThread ?: return
        try {
            t.join(timeoutMs)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        callListenThread = null
    }

}

/** 真出声——把安知写的那句话送去网关 `/tts` 合成 WAV，再用扬声器放出来。 */
object AnzhiVoiceOut {

    private const val TAG = "AnzhiVoiceOut"
    /** 1=安知点了发声就真放（默认），0=一律只落文字。 */
    const val VOICE_KEY = "anzhi_speak_voice"
    private const val VOICE_DEFAULT = 1
    /** 与 #51 同一把闸：不绑活动网络就没有默认路由，解析器一个包不发就返回 EAI_NODATA。 */
    private const val NET_BIND_KEY = "anzhi_net_bind"
    private const val NET_BIND_DEFAULT = 1
    /** 网关侧上限 1000 字，超了直接 400；这里先自削，别拿一个必然失败的请求去烧日志。 */
    private const val MAX_CHARS = 1000
    private const val CONNECT_TIMEOUT_MS = 10_000
    /** MiniMax 合成 + 静音门要几秒，给足。 */
    private const val READ_TIMEOUT_MS = 45_000

    private val pool = Executors.newSingleThreadExecutor()

    /** 正在播的那一句。 */
    @Volatile
    private var playing: MediaPlayer? = null
    /** 正在播那一句的临时文件；被 stopPlaying 提前掐掉时 onCompletion 不跑，得自己删 */
    @Volatile
    private var playingFile: File? = null
    private val playLock = Any()

    /** 总闸 `anzhi_speak_voice`（Settings.Secure，运行时可改，不用重编） */
    fun requestSpeak(context: Context, text: String, voice: String) {
        if (text.isBlank()) return
        val mode = try {
            Settings.Secure.getInt(context.contentResolver, VOICE_KEY, VOICE_DEFAULT)
        } catch (e: Exception) {
            Log.w(TAG, "读不到旋钮 $VOICE_KEY，按默认 $VOICE_DEFAULT 处理: ${e.message}")
            VOICE_DEFAULT
        }
        if (mode == 0) {
            Log.i(TAG, "$VOICE_KEY=0 ⇒ 这一句只落文字不出声")
            return
        }
        if (mode != 2 && voice.isBlank()) return        
        val appContext = context.applicationContext
        val payload = takeCodePoints(text, MAX_CHARS)
        pool.execute { run(appContext, payload) }
    }

    /** 按码点截断：`take(n)` 切在代理对中间会留半个 emoji，网关按字算也对不上 */
    private fun takeCodePoints(text: String, limit: Int): String {
        if (text.codePointCount(0, text.length) <= limit) return text
        return text.substring(0, text.offsetByCodePoints(0, limit))
    }

    private fun run(context: Context, text: String) {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.w(TAG, "发声没发出：网关地址或令牌为空")
            return
        }
        val wav = synthesize(context, base, token, text) ?: return
        play(context, text, wav)
    }

    private fun synthesize(
        context: Context,
        base: String,
        token: String,
        text: String,
        pos: String? = null,
    ): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/tts")
            val why = mutableListOf<String>()
            val net = boundNetworkOrNull(context, why)
            Log.i(TAG, "发声出站：${if (net == null) "未绑定 →" else "绑定网络 →"} ${url.host}（${why.joinToString()}）")
            val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", token)
            }

            val body = JSONObject().put("text", text)
            if (!pos.isNullOrBlank()) body.put("pos", pos)
            c.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = c.responseCode
            if (code != 200) {
                val detail = runCatching {
                    c.errorStream?.readBytes()?.toString(Charsets.UTF_8)?.take(160)
                }.getOrNull() ?: ""
                Log.w(TAG, "合成失败：HTTP $code $detail")
                return null
            }
            val contentType = c.contentType.orEmpty()
            val bytes = c.inputStream.use { it.readBytes() }
            if (!contentType.startsWith("audio/") || bytes.isEmpty()) {
                Log.w(TAG, "合成失败：回执不是音频（content-type=$contentType bytes=${bytes.size}）")
                return null
            }
            bytes
        } catch (e: Exception) {
            Log.w(TAG, "合成失败：${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** ⭐ 「这一通到底接通了没有」的**精确**判据。 */
    @Volatile var callPreciseState: Int = 0

    /** 现在能不能往通话上行写。 */
    fun callReadyForUplink(): Boolean = callPreciseState == 0 || callPreciseState == 1

    fun speakIntoCall(context: Context, text: String, voice: String): Boolean {
        if (text.isBlank()) return false

        if (!callReadyForUplink()) {
            Log.i(TAG, "通话上行 没说：这通还没接通（精确态=$callPreciseState，DIALING 阶段说对方听不见）")
            return false
        }

        val wav = runBlockingSynthesize(context, text, "fix:面前") ?: return false
        val ok = playToTelephony(context, wav)

        if (ok) noteCallSpoken(text)
        return ok
    }

    /** 攒「安知自己在这一通里说了什么」，供挂断时写摘要用。 */
    private val callSpokenLines: MutableList<String> =
        java.util.Collections.synchronizedList(mutableListOf<String>())

    private fun noteCallSpoken(text: String) {
        synchronized(callSpokenLines) {
            if (callSpokenLines.size >= 40) return

            callSpokenLines.add(takeCodePoints(text, 200))
        }
    }

    /** 交出去并清空（挂断收尾用）。 */
    fun takeCallSpoken(): List<String> {
        synchronized(callSpokenLines) {
            val snapshot = callSpokenLines.toList()
            callSpokenLines.clear()
            return snapshot
        }
    }

    /** 同步版合成（`speakIntoCall` 要拿到 bytes 才能算成功，不能像扬声器那条 fire-and-f… */
    private fun runBlockingSynthesize(context: Context, text: String, pos: String? = null): ByteArray? {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.w(TAG, "通话上行没发出：网关地址或令牌为空")
            return null
        }
        return synthesize(context, base, token, text, pos)
    }

    /** 「说」进通话上行 —— 把合成好的 WAV 灌进电话对端，而不是从扬声器放。 */
    private fun playToTelephony(context: Context, wav: ByteArray): Boolean {
        val file = File(context.cacheDir, "anzhi_call_up.wav")
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        return try {
            file.writeBytes(wav)

            val am = context.getSystemService(AudioManager::class.java)
            val telephonyOut = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            if (telephonyOut == null) {
                Log.w(TAG, "通话上行放弃：这台机没有 TYPE_TELEPHONY 输出设备")
                return false
            }

            extractor = MediaExtractor().apply { setDataSource(file.absolutePath) }
            val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: run {
                Log.w(TAG, "通话上行放弃：WAV 里没有音频轨")
                return false
            }
            extractor.selectTrack(trackIndex)
            val fmt = extractor.getTrackFormat(trackIndex)

            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: run {
                Log.w(TAG, "通话上行放弃：轨道缺 MIME")
                return false
            }

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(fmt, null, null, 0)
                start()
            }

            val sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val channelMask = if (channels == 1) {
                AudioFormat.CHANNEL_OUT_MONO
            } else {
                AudioFormat.CHANNEL_OUT_STEREO
            }
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                Log.w(TAG, "通话上行放弃：最小缓冲算不出来（$minBuf）")
                return false
            }

            track = AudioTrack.Builder()
                .setBufferSizeInBytes(minBuf)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .build()

            if (!track.setPreferredDevice(telephonyOut)) {
                Log.w(TAG, "通话上行放弃：setPreferredDevice(TYPE_TELEPHONY) 被拒")
                return false
            }
            track.play()

            val info = MediaCodec.BufferInfo()
            var sawInputEnd = false
            var sawOutputEnd = false
            var written = 0

            val deadline = android.os.SystemClock.elapsedRealtime() + 60_000L
            Log.i(TAG, "通话上行 开始: ${wav.size}B ${sampleRate}Hz ${channels}ch")
            while (!sawOutputEnd && android.os.SystemClock.elapsedRealtime() < deadline) {
                if (!sawInputEnd) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {

                        val buf = codec.getInputBuffer(inIdx)
                        if (buf == null) {
                            Log.w(TAG, "通话上行中断：getInputBuffer($inIdx) 返回 null（已写 ${written}B）")
                            return false
                        }
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            sawInputEnd = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    if (info.size > 0) {

                        val buf = codec.getOutputBuffer(outIdx)
                        if (buf == null) {
                            Log.w(TAG, "通话上行中断：getOutputBuffer($outIdx) 返回 null（已写 ${written}B）")
                            codec.releaseOutputBuffer(outIdx, false)
                            return false
                        }
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val n = track.write(buf, info.size, AudioTrack.WRITE_BLOCKING)
                        if (n < 0) {

                            Log.w(TAG, "通话上行中断：AudioTrack.write=$n（已写 ${written}B）")
                            codec.releaseOutputBuffer(outIdx, false)
                            return false
                        }
                        written += n
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) sawOutputEnd = true
                } else if (outIdx < 0 && outIdx != MediaCodec.INFO_TRY_AGAIN_LATER &&
                    outIdx != MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED &&
                    outIdx != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                ) {

                    Log.w(TAG, "通话上行放弃：解码器报错 outIdx=$outIdx（已写 ${written}B）")
                    return false
                }
            }
            if (!sawOutputEnd) {
                Log.w(TAG, "通话上行超时：60s 没等到流结束（已写 ${written}B）")
            }

            if (written <= 0) {
                Log.w(TAG, "通话上行失败：一个字节都没写进 telephony 口（解码成功但没输出）")
                return false
            }
            Log.i(TAG, "通话上行 结束 ${written}B PCM 已写进 telephony 口")
            true
        } catch (e: Exception) {
            Log.w(TAG, "通话上行失败：${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            runCatching { track?.stop() }
            runCatching { track?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            runCatching { file.delete() }
        }
    }

    // ── 「听」那一半 —— 通话下行 → ASR → 文字 ──

    /** 「听」：录通话下行（对方的声音）→ 网关 `/asr` → 文字。 */
    fun listenFromCall(context: Context, maxSeconds: Int = 20): String? {
        val seconds = maxSeconds.coerceIn(1, 60)
        val raw = recordDownlink(context, seconds) ?: return null
        return transcribe(context, raw)
    }

    /** 录一段通话下行，返 WAV 字节（带 44 字节头 —— 网关 `_wav_info` 从头解析真实采样率 */
    private fun recordDownlink(context: Context, seconds: Int): ByteArray? {
        val sampleRate = 16_000
        val channelMask = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        var record: AudioRecord? = null
        return try {
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)
            if (minBuf <= 0) {
                Log.w(TAG, "通话下行放弃：最小缓冲算不出来（$minBuf）")
                return null
            }
            val bufSize = maxOf(minBuf, sampleRate * 2 * seconds)

            record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .setEncoding(encoding)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "通话下行放弃：AudioRecord 没初始化起来（state=${record.state}）")
                return null
            }

            val pcm = java.io.ByteArrayOutputStream()
            val chunk = ShortArray(sampleRate / 10)      
            Log.i(TAG, "通话下行 开始: ${seconds}s ${sampleRate}Hz mono（源=VOICE_DOWNLINK）")
            record.startRecording()
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val deadline = startedAt + seconds * 1000L
            var readError = 0
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val n = record.read(chunk, 0, chunk.size)
                if (n < 0) {

                    readError = n
                    Log.w(TAG, "通话下行 read 报错 $n（已录 ${pcm.size()}B），提前收尾")
                    break
                }
                if (n == 0) continue
                for (i in 0 until n) {
                    val v = chunk[i].toInt()
                    pcm.write(v and 0xFF)
                    pcm.write((v shr 8) and 0xFF)
                }
            }
            val recordedMs = android.os.SystemClock.elapsedRealtime() - startedAt

            val body = pcm.toByteArray()

            val wantBytes = seconds * sampleRate * 2
            if (body.size < wantBytes / 2) {
                Log.w(TAG, "通话下行放弃：只录到 ${recordedMs}ms / ${seconds * 1000}ms" +
                    "（${body.size}B / 期望约 ${wantBytes}B，readError=$readError）")
                return null
            }
            Log.i(TAG, "通话下行 录到 ${body.size}B PCM，准备送 ASR")
            wrapWav(body, sampleRate, 1, 16)
        } catch (e: SecurityException) {
            Log.w(TAG, "通话下行失败：被权限挡住（CALL_AUDIO_INTERCEPTION 要镜像+白名单才生效）: ${e.message}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "通话下行失败：${e.javaClass.simpleName} ${e.message}")
            null
        } finally {

            runCatching { record?.stop() }
            runCatching { record?.release() }
        }
    }

    /** 给裸 PCM 套一个 44 字节 WAV 头（自己写，不引第三方 —— 就这一段固定结构）。 */
    private fun wrapWav(pcm: ByteArray, sampleRate: Int, channels: Int, bits: Int): ByteArray {
        val byteRate = sampleRate * channels * bits / 8
        val out = java.io.ByteArrayOutputStream(pcm.size + 44)
        fun le32(v: Int) = byteArrayOf(
            (v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte()
        )
        fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())
        out.write("RIFF".toByteArray()); out.write(le32(36 + pcm.size)); out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray()); out.write(le32(16))
        out.write(le16(1)); out.write(le16(channels))
        out.write(le32(sampleRate)); out.write(le32(byteRate))
        out.write(le16(channels * bits / 8)); out.write(le16(bits))
        out.write("data".toByteArray()); out.write(le32(pcm.size))
        out.write(pcm)
        return out.toByteArray()
    }

    /** 把 WAV 递到网关 `/asr`（multipart/form-data，字段名 `audio`，与网页端 bo… */
    private fun transcribe(context: Context, wav: ByteArray): String? {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.w(TAG, "通话下行没送出去：网关地址或令牌为空")
            return null
        }
        val boundary = "----anzhi" + System.currentTimeMillis()
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/asr")
            val why = mutableListOf<String>()
            val net = boundNetworkOrNull(context, why)
            val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                setRequestProperty("X-Anzhi-Token", token)
            }
            c.outputStream.use { os ->
                fun w(s: String) = os.write(s.toByteArray())
                w("--$boundary\r\n")
                w("Content-Disposition: form-data; name=\"audio\"; filename=\"call.wav\"\r\n")
                w("Content-Type: audio/wav\r\n\r\n")
                os.write(wav)
                w("\r\n--$boundary--\r\n")
            }
            val code = c.responseCode
            val bodyText = runCatching {
                (if (code == 200) c.inputStream else c.errorStream)
                    ?.readBytes()?.toString(Charsets.UTF_8)
            }.getOrNull().orEmpty()

            if (code != 200) {
                Log.w(TAG, "通话下行失败：ASR HTTP $code ${bodyText.take(160)}")
                return null
            }
            val text = runCatching { JSONObject(bodyText).optString("text", "") }.getOrDefault("")
            if (text.isBlank()) {
                Log.w(TAG, "通话下行失败：ASR 回了空文本（${bodyText.take(120)}）")
                return null
            }
            Log.i(TAG, "通话下行 结束 ${wav.size}B → \"${text.take(80)}\"")
            text
        } catch (e: Exception) {
            Log.w(TAG, "通话下行失败：${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun play(context: Context, text: String, wav: ByteArray) {

        val file = File(context.cacheDir, "anzhi_tts_${System.nanoTime()}.wav")
        var player: MediaPlayer? = null

        var handedOff: MediaPlayer? = null
        try {
            file.writeBytes(wav)
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(context, Uri.fromFile(file))
                prepare()
            }
            val mp = player as MediaPlayer
            handedOff = mp
            player = null                     
            val durationMs = mp.duration
            Log.i(TAG, "安知 发声开始: ${text.take(30)}｜${durationMs}ms ${wav.size}B")
            AnzhiIslandFeeds.onSpeakStart(text)
            mp.setOnCompletionListener {
                Log.i(TAG, "安知 发声结束 ${durationMs}ms")
                AnzhiIslandFeeds.onSpeakEnd()
                clearPlaying(it)
                it.release()
                file.delete()
            }
            mp.setOnErrorListener { erring, what, extra ->
                Log.w(TAG, "安知 发声中途失败 what=$what extra=$extra")
                AnzhiIslandFeeds.onSpeakEnd()
                clearPlaying(erring)
                erring.release()
                file.delete()
                true
            }

            stopPlaying()
            synchronized(playLock) {
                playing = mp
                playingFile = file
            }
            mp.start()
            handedOff = null                  
        } catch (e: Exception) {
            Log.w(TAG, "播放失败：${e.javaClass.simpleName} ${e.message}")
            (player ?: handedOff)?.release()
            handedOff = null
            file.delete()
        }
    }

    /** 回调里清引用。 */
    private fun clearPlaying(mp: MediaPlayer) {
        synchronized(playLock) {
            if (playing === mp) {
                playing = null
                playingFile = null
            }
        }
    }

    /** 停掉正在播的那一句，并把引用清掉。 */
    private fun stopPlaying() {
        val prev: MediaPlayer?
        val prevFile: File?
        synchronized(playLock) {
            prev = playing
            prevFile = playingFile
            playing = null
            playingFile = null
        }
        if (prev == null) return
        AnzhiIslandFeeds.onSpeakEnd()
        try {
            if (prev.isPlaying) prev.stop()
        } catch (e: Exception) {
            Log.d(TAG, "停上一句失败（可能已播完）: ${e.javaClass.simpleName}")
        }
        try {
            prev.release()
        } catch (_: Exception) {
        }

        try {
            prevFile?.delete()
        } catch (_: Exception) {
        }
    }

    /** 一通电话结束 → 把记录递给 VPS，由它生成摘要并入库（R2：判断在 VPS）。 */
    fun reportCallSummary(
        context: Context,
        lines: List<String>,
        spoken: List<String>,
        seconds: Long,
    ) {
        if (lines.isEmpty() && spoken.isEmpty()) {

            Log.i(TAG, "通话摘要 没递：这一通没录到任何内容（${seconds}s）")
            return
        }

        if (lines.isEmpty()) {
            Log.i(TAG, "通话摘要 只有安知说的话 ${spoken.size} 句（「听」没收到内容，${seconds}s）")
        } else if (spoken.isEmpty()) {
            Log.i(TAG, "通话摘要 只有对方说的话 ${lines.size} 句（安知这通没开口，${seconds}s）")
        }
        val appContext = context.applicationContext
        Thread({
            val base = VpsConfig.apiUrl(appContext)
            val token = VpsConfig.apiToken(appContext)
            if (base.isBlank() || token.isBlank()) {
                Log.w(TAG, "通话摘要 递失败：网关地址或令牌为空")
                return@Thread
            }
            var conn: HttpURLConnection? = null
            try {
                val payload = JSONObject().apply {
                    put("call_summary", JSONObject().apply {
                        put("seconds", seconds)
                        put("lines", JSONArray(lines))

                        put("spoken", JSONArray(spoken))
                        put("at", System.currentTimeMillis() / 1000)
                    })

                    put("chat_id", "anzhi_phone_call")
                }
                val url = URL("${base.trimEnd('/')}/proxy_chat")
                val why = mutableListOf<String>()
                val net = boundNetworkOrNull(appContext, why)
                val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
                conn = c
                c.apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("X-Anzhi-Token", token)
                }
                c.outputStream.use { it.write(payload.toString().toByteArray()) }
                val code = c.responseCode
                val body = runCatching {
                    (if (code == 200) c.inputStream else c.errorStream)
                        ?.readBytes()?.toString(Charsets.UTF_8)
                }.getOrNull().orEmpty()
                if (code == 200) {
                    Log.i(TAG, "通话摘要 已递上去: ${lines.size} 句 / ${seconds}s（回执 ${body.take(120)}）")
                } else {
                    Log.w(TAG, "通话摘要 递失败：HTTP $code ${body.take(200)}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "通话摘要 递失败：${e.javaClass.simpleName} ${e.message}")
            } finally {
                conn?.disconnect()
            }
        }, "anzhi-call-summary").also { it.isDaemon = true; it.start() }
    }

    /** 把出站 socket 绑到活动网络（#51 那把闸）。 */
    fun boundNetworkOrNull(context: Context, reason: MutableList<String>): android.net.Network? {
        return try {
            if (Settings.Secure.getInt(context.contentResolver, NET_BIND_KEY, NET_BIND_DEFAULT) == 0) {
                reason.add("旋钮 $NET_BIND_KEY=0")
                return null
            }
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: run {
                reason.add("无 ConnectivityManager")
                return null
            }
            val net = cm.activeNetwork ?: run {
                reason.add("无 activeNetwork")
                return null
            }
            val caps = cm.getNetworkCapabilities(net)
            if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                reason.add("活动网络没有 INTERNET 能力")
                return null
            }
            reason.add("netId=${net.netId}")
            net
        } catch (e: Exception) {
            reason.add("取网络异常 ${e.javaClass.simpleName}")
            null
        }
    }
}
