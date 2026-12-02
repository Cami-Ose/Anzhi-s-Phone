package com.anzhi.os

import android.anzhi.IAnzhiCoreService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Vibrator
import android.provider.Settings
import android.provider.Telephony
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.anzhi.os.action.ActionExecutor
import com.anzhi.os.action.AnzhiAction
import com.anzhi.os.cdp.VpsBrainProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** 安知手机 系统级管理服务。 */
class AnzhiManagerService : Service() {

    companion object {
        private const val TAG = "AnzhiManagerService"
        private const val NOTIFICATION_ID = 2
        private const val CHANNEL_ID = "anzhi_manager"

        /** 安知 speak → 仪表盘卡片的进程内广播（只发给自己） */
        const val ACTION_ANZHI_SPEAK = "com.anzhi.os.action.ANZHI_SPEAK"

        const val EXTRA_SPEAK_TEXT = "text"
        const val EXTRA_SPEAK_EMERGENCY = "emergency"

        // ── AnzhiCore 系统服务组件（显式 bind 用；见 bindAnzhiCore） ──
        private const val CORE_PACKAGE = "com.anzhi.core"
        private const val CORE_SERVICE_CLASS = "com.anzhi.core.AnzhiCoreService"

        // ── 唤醒系统的事件入口（README §九） ──
        @Volatile
        private var wakeRef: AnzhiWakeManager? = null

        // ── AnzhiCore 的 AIDL 代理（bind 到手就缓存，全进程共享） ──
        @Volatile
        var coreProxy: IAnzhiCoreService? = null
            private set

        /** 进程内共享的审计口，tk-5809db00）。 */
        @Volatile
        var sharedAuditLog: AnzhiAuditLog? = null
            private set

        /** 服务实例本身：抓界面 / 直达界面 / 开 PWA 这几件事的实现都在实例里，
            ActionExecutor 通过它转过去，不另写一份。 */
        @Volatile
        var sharedSelf: AnzhiManagerService? = null

        /** 抓当前屏幕的明面内容递上 VPS。服务没起来就如实报，不假装抓了。 */
        fun sharedCaptureScreen(): Pair<Boolean, String> =
            sharedSelf?.let { com.anzhi.os.service.captureScreen(it) }
                ?: (false to "安知服务还没起来，抓不了")

        /** 打开一个 PWA 页。 */
        fun sharedOpenPwa(page: String): Pair<Boolean, String> =
            sharedSelf?.openPwaPageFor(page) ?: (false to "安知服务还没起来，开不了")

        /** 直达某个 App 的某个界面。 */
        fun sharedOpenTarget(target: String, path: String): Pair<Boolean, String> =
            sharedSelf?.openTargetFor(target, path) ?: (false to "安知服务还没起来，跳不了")

        fun feedForegroundApp(packageName: String?) {
            if (!packageName.isNullOrBlank()) wakeRef?.onAppSwitched(packageName)
        }

        /** 测试通道："我批准你写测试的脚本手动触发"）：当场跑一轮真唤醒。 */
        fun forceWakeFromShell(): Boolean {
            val wm = wakeRef ?: return false
            wm.triggerWake(AnzhiWakeManager.WakeReason.MANUAL_TEST, isEmergency = false)
            return true
        }

        fun feedCamiChatted(context: Context) {
            val wm = wakeRef
            if (wm != null) {
                wm.onCamiChatted()
            } else {

                Log.w(TAG, "ManagerService 实例不在，沉默冷却清零走兜底落库")
                AnzhiWakeManager.markCamiChatted(context.applicationContext)
            }
        }

        /** 仪表盘上 Cami 划走安知的卡片 → 记一次连续沉默。 */
        fun feedCamiDismissedCard() {
            wakeRef?.onCamiDismissedCard()
        }

        /** 短信入料口（SIM 轨，。 */
        fun feedIncomingSms(context: Context, from: String?, body: String?, fromShell: Boolean = false) {
            if (from.isNullOrBlank() || body.isNullOrBlank()) {
                Log.w(TAG, "短信缺发送方或缺正文，丢弃（from=${from?.length ?: 0} 字符、body=${body?.length ?: 0} 字符）")
                return
            }
            val wm = wakeRef
            if (wm != null) {
                wm.onIncomingSms(from, body, fromShell)
            } else {
                Log.w(TAG, "ManagerService 实例不在，短信走兜底落库（不会唤醒安知，等下一轮闹钟带出去）")
                AnzhiWakeManager.recordIncomingSms(context.applicationContext, from, body)
            }
        }

        /** 通知正文入信息板（通知助手进来，与短信共用同一个解析器）。 */
        fun feedInfoBoardText(context: Context, text: String) {
            val wm = wakeRef
            if (wm != null) {
                wm.ingestBoardFromText(text)
            } else {
                // 服务被杀之后通知还在流 —— 这恰恰是取件码最容易丢的时刻，走兜底。
                AnzhiWakeManager.recordBoardText(context.applicationContext, text)
            }
        }

        /** 读信息板（给 UI 用，不含已经用掉的）。 */
        fun readInfoBoard(context: Context): List<JSONObject> {
            val wm = wakeRef
            if (wm != null) return wm.readLiveBoard()
            Log.d(TAG, "ManagerService 实例不在，信息板读不到")
            return emptyList()
        }

        /** Cami 点了复制：把码交出去并标记已用。 */
        fun consumeInfoBoardItem(context: Context, kind: String, code: String): Boolean {
            val wm = wakeRef ?: return false
            return wm.markBoardUsed(kind, code)
        }
    }

    // ── 核心组件 ──

    private lateinit var sessionStore: AnzhiSessionStore
    private lateinit var deviceId: String
    private lateinit var auditLog: AnzhiAuditLog

    /** 与 AnzhiCore 的绑定；非 null 表示已 bind，销毁时要 unbind */
    private var anzhiCoreConnection: ServiceConnection? = null

    // ── 唤醒自触发（README §九） ──
    private val wakeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeManager: AnzhiWakeManager? = null
    private var screenReceiver: BroadcastReceiver? = null

    /** 唤醒轮的动作执行端接线）。 */
    private var wakeActionExecutor: ActionExecutor? = null

    /** CPU 温度阀门（喂 wakeManager 的过热紧急唤醒）；与 wakeManager 同生同死 */
    private var thermalGuard: ThermalGuard? = null

    // ── Binder ──

    private val binder = object : IAnzhiService.Stub() {

        override fun getSessionHistory(sessionId: String): String {
            enforceSubmitPermission()

            return try {
                sessionStore.getSessionHistoryJson(sessionId, 100).toString()
            } catch (e: Exception) {
                Log.e(TAG, "取会话历史失败: $sessionId", e)
                auditLog.log("history_read_failed", "${e.javaClass.simpleName}: ${e.message}")
                JSONObject().apply {
                    put("error", "history_read_failed")
                    put("message", e.message ?: e.javaClass.simpleName)
                }.toString()
            }
        }

        override fun endSession(sessionId: String) {
            enforceSubmitPermission()

            var deleted = false
            try {
                deleted = sessionStore.deleteSession(sessionId, Binder.getCallingUid())
            } catch (e: Exception) {
                Log.e(TAG, "结束会话失败: $sessionId", e)
                auditLog.log("session_delete_failed", "${e.javaClass.simpleName}: ${e.message}")
            }
            if (deleted) {
                Log.i(TAG, "结束会话: $sessionId")
            } else {
                Log.w(TAG, "结束会话没有生效: $sessionId" +
                    "（协作已从内存移除，但库里的会话与消息都还在）")
                auditLog.log("session_end_noop",
                    "session=$sessionId uid=${Binder.getCallingUid()}")
            }
        }

        override fun listSessions(limit: Int): String {
            enforceSubmitPermission()
            val uid = Binder.getCallingUid()
            val arr = JSONArray()
            try {
                val sessions = sessionStore.listSessions(uid, limit)
                for (s in sessions) {
                    arr.put(JSONObject().apply {
                        put("sessionId", s.sessionId)
                        put("title", s.title)
                        put("createdAt", s.createdAt)
                        put("updatedAt", s.updatedAt)
                        put("messageCount", s.messageCount)
                    })
                }
            } catch (e: Exception) {
                Log.e(TAG, "列会话失败: uid=$uid", e)
                auditLog.log("session_list_failed", "${e.javaClass.simpleName}: ${e.message}")

                return JSONObject().apply {
                    put("error", "session_list_failed")
                    put("message", e.message ?: e.javaClass.simpleName)
                }.toString()
            }
            return arr.toString()
        }
    }

    // ── Service 生命周期 ──

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "安知 Manager Service 启动")

        AnzhiBootReceiver.healAccessibilitySlot(this)

        sessionStore = AnzhiSessionStore(this)
        auditLog = AnzhiAuditLog(this)

        sharedAuditLog = auditLog
        sharedSelf = this

        deviceId = try {
            android.provider.Settings.Secure.getString(
                contentResolver,
                android.provider.Settings.Secure.ANDROID_ID
            ) ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "读 ANDROID_ID 失败: ${e.javaClass.simpleName} ${e.message}")
            ""
        }
        if (deviceId.isBlank()) {

            deviceId = "unknown-" + android.os.Build.MODEL
            Log.w(TAG, "ANDROID_ID 为空，退回 $deviceId")
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        showWatermark()

        AnzhiIslandFeeds.start(this)

        bindAnzhiCore()

        startWakeSystem()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        unbindAnzhiCore()
        stopWakeSystem()
        hideWatermark()
        AnzhiIslandFeeds.stop()

        Log.i(TAG, "安知 Manager Service 停止")
        super.onDestroy()
    }

    // ── AnzhiCore 系统服务：把它拉起来 ──

    /** 把 AnzhiCore 拉起来并保持连接。 */
    private fun bindAnzhiCore() {
        if (anzhiCoreConnection != null) return
        val intent = Intent().setComponent(ComponentName(CORE_PACKAGE, CORE_SERVICE_CLASS))
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {

                coreProxy = IAnzhiCoreService.Stub.asInterface(service)

                val alive = try {
                    service.pingBinder()
                } catch (e: Exception) {
                    Log.e(TAG, "pingBinder(AnzhiCore) 异常: ${e.message}")
                    false
                }
                if (alive) {
                    Log.i(TAG, "AnzhiCore 已连上，AIDL 代理可用（pingBinder=true）")
                } else {

                    Log.e(TAG, "AnzhiCore 已连上但 binder 不响应（记审计）")
                    auditLog.log("anzhi_core_proxy_dead", "bound=$name")
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {

                coreProxy = null
                Log.e(TAG, "AnzhiCore 进程断开，缓存的 AIDL 代理已失效（记审计）")
                auditLog.log("anzhi_core_disconnected", "name=$name")
            }
        }
        val bound = try {
            bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.e(TAG, "bindService(AnzhiCore) 抛异常: ${e.message}")
            auditLog.log("anzhi_core_bind_threw", e.message ?: "unknown")
            false
        }
        if (!bound) {
            Log.e(TAG, "AnzhiCore bind 失败：这条降级仍在（输入注入继续走 InputManager 隐藏 API）")
            auditLog.log("anzhi_core_bind_failed", "package=$CORE_PACKAGE")
            return
        }
        anzhiCoreConnection = connection
    }

    private fun unbindAnzhiCore() {
        coreProxy = null
        val connection = anzhiCoreConnection ?: return
        anzhiCoreConnection = null
        try {
            unbindService(connection)
        } catch (e: Exception) {
            Log.w(TAG, "unbindService(AnzhiCore) 异常: ${e.message}")
        }
    }

    // ── 唤醒自触发（README §九） ──

    private fun startWakeSystem() {
        val wm = AnzhiWakeManager(this, wakeScope, auditLog)
        wm.onWakeTriggered = { ctx -> runWakeRound(ctx) }
        wm.onSpeakRequested = { text, isEmergency -> broadcastSpeak(text, isEmergency) }
        wakeManager = wm
        wakeRef = wm
        wm.start()

        // ── 位置采集（按距离采点）──
        // 起不来就如实记一笔，不假装在采 —— 定位关着、没权限都会走到这儿
        if (!com.anzhi.os.hardware.AnzhiLocationProbe.start(this)) {
            Log.w(TAG, "位置采集没起来（权限或定位服务），上下文里不会有位置")
        }

        // ── CPU 温度源 ──
        val guard = ThermalGuard(this, wakeScope)
        guard.onThermalStatus = { status -> wm.onThermalStatusChanged(status) }
        thermalGuard = guard
        guard.start()

        // ── 日程提醒 ──
        // 以前 onCalendarEventDue() 有实现没调用方；这里补上那个定时源。
        // 排不进闹钟/读不到日历都只是这一项不响，不影响唤醒本身。
        runCatching { AnzhiCalendarWatch.attach(this, wm) }
            .onFailure { e ->
                Log.w(TAG, "日程提醒没起来: ${e.javaClass.simpleName} ${e.message}")
                auditLog.log("calendar_watch_failed", e.message?.take(160) ?: "unknown")
            }

        wakeScope.launch {

            guard.currentTemp.collect(kotlinx.coroutines.flow.FlowCollector { temp ->

                try {
                    if (temp > 0) wm.onCpuTempChanged(temp)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "温度喂给唤醒系统失败（继续收集）: ${e.javaClass.simpleName} ${e.message}")
                }
            })
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {

                        try {
                            wakeManager?.onScreenOn()
                        } catch (e: Exception) {
                            Log.w(TAG, "亮屏回调失败: ${e.javaClass.simpleName}: ${e.message}")
                        }

                        // 锁屏整在 SystemUI 里（AnzhiKeyguardTuning，ROM 侧默认开），
                        // app 这边不拉任何界面 —— 亮屏归系统管。
                    }
                    Intent.ACTION_SCREEN_OFF -> try {
                        wakeManager?.onScreenOff()
                    } catch (e: Exception) {
                        Log.w(TAG, "熄屏回调失败: ${e.javaClass.simpleName}: ${e.message}")
                    }
                }
            }
        }
        try {
            registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            )
            screenReceiver = receiver
        } catch (e: Exception) {
            Log.e(TAG, "亮/熄屏监听注册失败，连续使用那条唤醒时机不可用: ${e.message}")
            auditLog.log("wake_screen_receiver_failed", e.message ?: "")
        }
    }

    private fun stopWakeSystem() {
        wakeRef = null
        runCatching { AnzhiCalendarWatch.detach(this) }
        screenReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {}
        }
        screenReceiver = null
        thermalGuard?.stop()
        thermalGuard = null
        wakeManager?.stop()
        wakeManager = null

        wakeScope.cancel()
    }

    /** 一轮唤醒：把 WakeManager 组装好的上下文发给 VPS 的安知，取回 actions JSON。 */
    private fun runWakeRound(wakeContext: JSONObject) {

        val url = VpsConfig.apiUrl(this)
        val token = VpsConfig.apiToken(this)
        if (url.isBlank() || token.isBlank()) {
            Log.w(TAG, "唤醒轮次没有发出：VPS 地址或令牌还没在设置界面填")
            auditLog.log("wake_skipped_unconfigured", "url_blank=${url.isBlank()} token_blank=${token.isBlank()}")

            wakeManager?.onWakeResponse(JSONObject())
            return
        }
        val wm = wakeManager
        if (wm == null) {

            Log.w(TAG, "唤醒轮次作废：wakeManager 已经没了（stopWakeSystem 清过），本轮跳过")
            auditLog.log("wake_skipped_no_manager", "wakeManager=null")
            return
        }
        wakeScope.launch {
            try {
                val provider = VpsBrainProvider({ url }, { token }, appContext = this@AnzhiManagerService)
            val reply = try {
                provider.wakeWithContext(wakeContext)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "唤醒轮次调用失败: ${e.message}")
                null
            }
            val parsed = reply?.let { extractJsonObject(it) }
            if (parsed == null) {

                val plainSpeak = Settings.Secure.getInt(
                    contentResolver, "anzhi_wake_speak_plain", 0
                ) == 1
                if (plainSpeak && !reply.isNullOrBlank()) {
                    Log.i(TAG, "唤醒回复不是 actions JSON，但 anzhi_wake_speak_plain=1 ⇒ 按一句正文交给 speak")
                    auditLog.log("wake_plain_speak", "len=${reply.length} head=${reply.take(60)}")
                    wm.onWakeResponse(
                        JSONObject()
                            .put("actions", JSONArray().put(JSONObject().put("type", "speak").put("text", reply)))
                            .put("why", "plain_text")
                    )
                } else {
                    Log.e(TAG, "安知的唤醒回复不是 actions JSON，本轮按\"什么都不做\"处理。原文=${reply?.take(200) ?: "null"}")
                    auditLog.log("wake_reply_unparsed", (reply ?: "null").take(200))
                    wm.onWakeResponse(JSONObject())
                }
            } else {
                wm.onWakeResponse(parsed) { action ->

                    executeWakeAction(action)
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {

                Log.i(TAG, "唤醒轮被取消（服务正在停），本轮不再收尾")
                throw e
            } catch (e: Exception) {

                Log.e(TAG, "唤醒轮协程异常: ${e::class.java.simpleName}: ${e.message}" +
                    " ⇒ 归还唤醒锁并续排闹钟")
                auditLog.log("wake_round_crashed", "${e::class.java.simpleName}: ${e.message}")
                wm.releaseWakeLock("唤醒轮协程异常")

                wm.onWakeResponse(JSONObject())
            }
        }
    }

    /** 唤醒轮的一个非 speak 动作 → ActionExecutor。 */
    private fun executeWakeAction(action: JSONObject) {
        val type = action.optString("type", "")
        if (type.isBlank()) {
            Log.w(TAG, "唤醒轮收到没有 type 的 action，忽略")
            return
        }
        wakeScope.launch {
            try {
                val map = LinkedHashMap<String, Any?>()
                action.keys().forEach { k -> if (k != "type") map[k] = jsonValue(action.opt(k)) }
                map["action_type"] = type

                val executor = wakeActionExecutor
                    ?: ActionExecutor(
                        context = this@AnzhiManagerService,
                        // ask_user 靠这条：问句当一次开口发出去 ——
                        // 通知栏会弹、锁屏会亮、点一下进聊天，她答完下一轮就回来了
                        onSpeak = { text, _, _ ->
                            wakeManager?.handleSpeakAction(text, isEmergency = false)
                        }
                    ).also { wakeActionExecutor = it }
                val parsed = AnzhiAction.fromMap(map)
                val result = executor.executeLocked(parsed, description = "唤醒轮 $type")

                // ==== type_text 回执脱敏（R13）====
                val safeDetail =
                    if (type == "type_text") "••••（${result.detail.length} 字符，内容不进记录）"
                    else result.detail

                if (result.success) {
                    Log.i(TAG, "唤醒轮动作已执行：$type → ${safeDetail.take(120)} (${result.durationMs}ms)")
                    auditLog.log("wake_action_done", "type=$type ok=true detail=${safeDetail.take(160)}")
                } else {
                    Log.w(TAG, "唤醒轮动作失败：$type → ${safeDetail.take(120)}")
                    auditLog.log("wake_action_failed", "type=$type detail=${safeDetail.take(160)}")
                }

                // listen 录到的音频：唤醒轮只发一次请求、不续轮，不补这一轮她永远听不到。
                if (type == "listen") {
                    try {
                        val voice = VpsBrainProvider(
                            { VpsConfig.apiUrl(this@AnzhiManagerService) },
                            { VpsConfig.apiToken(this@AnzhiManagerService) },
                            appContext = this@AnzhiManagerService,
                        ).wakeFollowUpWithAudio()
                        if (!voice.isNullOrBlank()) {
                            Log.i(TAG, "听完那段说了 ${voice.length} 字")
                            wakeManager?.handleSpeakAction(voice, isEmergency = false)
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "音频续轮失败: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {

                Log.i(TAG, "唤醒轮动作被取消（服务正在停）：$type")
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "唤醒轮动作异常：$type — ${e.message}")
                auditLog.log("wake_action_error", "type=$type error=${e.message?.take(160)}")
            }
        }
    }

    /** org.json 值 → Kotlin 值：JSONArray 变 List，好让 AnzhiAction.fro… */
    private fun jsonValue(value: Any?): Any? = when (value) {

        JSONObject.NULL -> null
        is JSONArray -> {
            val list = mutableListOf<Any?>()
            for (i in 0 until value.length()) list.add(jsonValue(value.opt(i)))
            list
        }
        is JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            val ks = value.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                m[k] = jsonValue(value.opt(k))
            }
            m
        }
        else -> value
    }

    /** 模型常把 JSON 包在 ```json 围栏或前后废话里，这里只取第一个 { 到最后一个 } */
    private fun extractJsonObject(raw: String): JSONObject? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return try {
            JSONObject(raw.substring(start, end + 1))
        } catch (_: Exception) {
            null
        }
    }

    /** speak → 仪表盘卡片。 */
    private fun broadcastSpeak(text: String, isEmergency: Boolean) {
        try {
            sendBroadcast(
                Intent(ACTION_ANZHI_SPEAK)
                    .setPackage(packageName)
                    .putExtra(EXTRA_SPEAK_TEXT, text)
                    .putExtra(EXTRA_SPEAK_EMERGENCY, isEmergency)
            )
        } catch (e: Exception) {
            Log.w(TAG, "speak 广播没发出去（非致命，通知栏卡片已发）: ${e.message}")
        }
    }

    // ── 全局水印（TYPE_APPLICATION_OVERLAY，盖在桌面与所有应用之上） ──

    private var watermarkView: TextView? = null

    private fun showWatermark() {
        if (watermarkView != null) return
        val density = resources.displayMetrics.density
        val view = TextView(this).apply {
            text = "enzosphere"
            setTextColor(android.graphics.Color.WHITE)
            alpha = 0.42f
            textSize = 12f
            letterSpacing = 0.18f

            setShadowLayer(2f, 0f, 0f, 0x80000000.toInt())
            typeface = try {
                resources.getFont(R.font.fusion_pixel)
            } catch (_: Exception) {
                Typeface.DEFAULT_BOLD
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            x = (16 * density).toInt()
            y = (96 * density).toInt()
        }
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).addView(view, params)
            watermarkView = view
            Log.i(TAG, "全局水印已挂上")
        } catch (e: Exception) {
            Log.w(TAG, "全局水印挂载失败: ${e.message}")
        }
    }

    private fun hideWatermark() {
        watermarkView?.let {
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it)
            } catch (_: Exception) {
            }
        }
        watermarkView = null
    }

    /**
     * 把工具调用 JSON 变成可以落审计库的形态。
     *
     * 只抹 `type_text` 的 `text`——那是可能出现密码的唯一字段。
     * 别的动作（tap/swipe/open_app/...）原样留着，记录页要看得见她按了哪、开了哪个包。
     *
     * 抹法是**换成描述**而不是删掉：记录页上还看得出「输入了 12 个字符」，
     * 只是看不到内容。全删的话这条记录就变成「输入了（空）」，等于把事实也一起丢了。
     */
    private fun redactToolJson(toolJson: JSONObject): String {
        val type = toolJson.optString("action_type", "")
        if (type != "type_text") return toolJson.toString()

        return try {
            val copy = JSONObject(toolJson.toString())
            val raw = copy.optString("text", "")
            copy.put("text", "••••（${raw.length} 字符，内容不进记录）")
            copy.toString()
        } catch (e: Exception) {
            // 复制失败时宁可只留类型，也不把原文漏出去
            Log.w(TAG, "工具载荷脱敏失败，退化为只记类型: ${e.message}")
            JSONObject().put("action_type", type).put("text", "••••").toString()
        }
    }



    /** ActionExecutor 那条路进来的形态：参数已经是拆开的字符串。 */
    internal fun openPwaPageFor(page: String): Pair<Boolean, String> =
        com.anzhi.os.service.openPwaPage(this, page)

    /**
     * 直达某个 App 的某个界面（PLAN 第二节 `open_target`）。
     *
     * 和 `open_app` 的区别：`open_app` 只到首页（monkey 起 LAUNCHER），
     * 这个能到「微信扫一扫」这种具体界面 —— 靠 APK manifest 里注册的 scheme。
     *
     * 参数：
     * - `target`：包名 / 应用名 / 完整 URI，三种都认
     * - `path`：可选，给 scheme 补的路径（如 `dl/scan`）
     *
     * 解析不到就**如实报失败**，不硬造一条没人接的 intent ——
     * 那种「以为成功了、其实跳转失败」是最难查的。
     */
    private fun openTarget(args: JSONObject): Pair<Boolean, String> {
        val target = args.optString("target", args.optString("app_name", "")).trim()
        if (target.isEmpty()) {
            return false to "open_target 缺少 target（包名 / 应用名 / 完整 URI 都行）"
        }
        val path = args.optString("path", "").trim()
        if (target.length > 300 || path.length > 300) {
            return false to "target/path 太长"
        }

        val intent = com.anzhi.os.action.AnzhiIntentTable.resolve(this, target, path)
            ?: return false to "没有 App 能接「$target」${if (path.isEmpty()) "" else " + $path"}"

        return try {
            startActivity(intent)
            auditLog.log("open_target", "target=${target.take(120)} path=${path.take(120)}")
            true to "打开: $target${if (path.isEmpty()) "" else "/$path"}"
        } catch (e: Exception) {
            false to "跳转失败: ${e.javaClass.simpleName}"
        }
    }

    /** ActionExecutor 那条路进来的形态：参数已经是拆开的字符串。 */
    internal fun openTargetFor(target: String, path: String): Pair<Boolean, String> =
        openTarget(JSONObject().put("target", target).put("path", path))

    /** 截屏并 base64。 */
    private fun screencapBase64(): Pair<Boolean, String> {
        coreScreencapBase64()?.let { return true to it }
        return shellScreencapBase64()
    }

    /** 走 AnzhiCore 的免同意截屏。 */
    private fun coreScreencapBase64(): String? = try {
        val pfd = coreProxy?.captureScreen(Display.DEFAULT_DISPLAY)
        val bytes = pfd?.let {
            ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() }
        }
        if (bytes == null || bytes.isEmpty()) {
            Log.w(TAG, "AnzhiCore 截屏不可用，退回 shell screencap")
            null
        } else {
            Log.i(TAG, "AnzhiCore 截屏成功（免同意，没问过用户）: ${bytes.size} bytes")

            auditLog.log("screencap_core", "bytes=${bytes.size}")
            android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        }
    } catch (e: Exception) {
        Log.w(TAG, "AnzhiCore 截屏异常，退回 shell: ${e.message}")
        null
    }

    /** 兜底那条：shell `screencap -p` 写自己的 cacheDir（老坑见上面那段注释）。 */
    private fun shellScreencapBase64(): Pair<Boolean, String> {
        val file = File(cacheDir, "anzhi_screen.png")
        val startedAt = System.currentTimeMillis()
        file.delete()
        val (code, out) = com.anzhi.os.service.exec("screencap -p ${file.absolutePath}")
        val fresh = file.exists() && file.length() > 0L && file.lastModified() >= startedAt
        if (code != 0 || !fresh) {
            file.delete()
            return false to "截图失败(exit=$code, 新图=$fresh): ${out.take(200)}"
        }
        return try {
            val bytes = file.readBytes()
            true to android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        } finally {
            file.delete()
        }
    }

    // ── 权限检查 ──

    /** 调用方闸门。 */
    private fun enforceSubmitPermission() {
        val callingUid = Binder.getCallingUid()
        val myUid = android.os.Process.myUid()
        if (callingUid == myUid || callingUid == android.os.Process.SYSTEM_UID) return

        Log.w(TAG, "拒绝非系统调用方 uid=$callingUid")
        throw SecurityException("需要 com.anzhi.os.permission.SUBMIT_ANZHI_REQUEST（uid=$callingUid）")
    }

    // ── 通知 ──

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "安知手机 管理",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "安知手机 系统服务在后台运行"

                enableVibration(false)
                setSound(null, null)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("安知手机")
                .setContentText("系统服务运行中")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setOngoing(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("安知手机")
                .setContentText("系统服务运行中")
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setOngoing(true)
                .build()
        }
    }

    // ── 工具方法 ──

    private fun errorResponse(message: String): String = JSONObject().apply {
        put("sessionId", "")
        put("response", "")
        put("status", "error")
        put("error", message)
    }.toString()
}

// ==== 短信/通知解析（取件码 · 验证码） ====
//
// 解析器移植自 pain505/1「取件码管家」(MIT) 的 core/PickupParser.kt 与 105 条语料，
// 原项目 https://github.com/pain505/1。正则字面量与原作逐字对齐 —— 那套语料
// (含 22 条必须拒收的负样本) 是取件码解析最值钱的部分，改规则前先跑语料。
//
// 放在本文件而不是新开 .kt：新增源文件会让 soong glob 过期，付全树重描
// (本机实测 40+ 分钟 / 12.5GB 顶到 OOM 线)。见台账 2026-11-04 L184。

/** 一条解析结果。 */
internal data class InfoBoardItem(
    /** 取件码 / 验证码本体；命中关键词但没抓到码时为空串 */
    val code: String = "",
    /** 命中的关键词（取件码 / 取件号 / 验证码 …） */
    val keyword: String = "",
    /** 快递公司或来源 */
    val courier: String? = null,
    /** 网点名（菜鸟驿站(阳光花园店) 的「阳光花园店」） */
    val station: String? = null,
    /** 备注（「请24小时内取件」这类原文片段） */
    val note: String? = null,
    /** 原文（截断到 300 字） */
    val rawText: String = "",
    val eventTime: Long = 0L,
    /** 过期时刻；null = 没有明确过期时间，按类型默认 */
    val expireAt: Long? = null
)

internal object PickupParser {

    // ── 关键词权重（"提货码" 原作里重复出现，取最大值 100） ──
    private val KEYWORD_WEIGHTS: Map<String, Int> = linkedMapOf(
        "取件码" to 100,
        "取货码" to 100,
        "提货码" to 100,
        "取货号" to 100,
        "取件号" to 100,
        "取件编码" to 100,
        "取包裹码" to 100,
        "取件密码" to 90,
        "开门码" to 90,
        "开柜码" to 90,
        "包裹码" to 80,
        "快件码" to 80,
        "验证码" to 50
    )

    /** 关键词按长度倒序（命中最长者优先） */
    private val ALL_KEYWORDS: List<String> = KEYWORD_WEIGHTS.keys.sortedByDescending { it.length }

    /** 验证码只有在同文出现这些词之一时才算取件关键词 */
    private val VERIFY_HINTS = Regex("快递柜|驿站|取件|包裹")

    private val RESERVED_NUMBERS = setOf(
        "11183", "11185", "95554", "95338", "4001", "10086", "10010", "10000", "12305", "95311"
    )

    /** 强取件特征：出现即可豁免消息级黑名单 */
    private val STRONG_FEATURES = Regex(
        "取件码|取货码|提货码|取件号|凭码|货架号|柜号|驿站|快递柜|丰巢|菜鸟|兔喜|妈妈驿站"
    )

    private val BLACKLIST_GENERIC = Regex(
        "余额|话费|流量|积分|账单|消费|扣费|充值|还款|信用卡|贷款|中奖|领取优惠券|点击链接|退订|外卖|已送达|送达时间|骑手|点餐"
    )
    private val BLACKLIST_VERIFY = Regex("验证码")
    private val BLACKLIST_CARRIER = Regex("955\\d{2}|10086|10010|10000|106\\d{8}")

    private val SHELF_PREFIX = Regex("货架号|货架|柜号|柜子号|箱号|编号|格口")
    private val CLUSTER_SEP = Regex("[,，、;；\\s]+")
    private val SENSITIVE_AROUND = Regex("元|分钟|小时|天|kg|克|电话|手机|订单|运单|编号")
    private val ACTION_WORDS = Regex("领取|取出|凭|取件|取货|及时|尽快|速取|出示")
    private val PURE_1_2_DIGITS = Regex("^\\d{1,2}$")

    private val PHONE_11 = Regex("1[3-9]\\d{9}")
    private val PHONE_MASKED = Regex("1[3-9]\\d[*xX]{2,}\\d{2,4}")
    private val PHONE_PREFIX_TAIL = Regex("1[3-9]$")

    private const val HYPHEN_TEXT = "[A-Za-z0-9]{1,6}(?:-[A-Za-z0-9]{1,6}){1,3}"
    private val TOKEN_RE = Regex(
        "(?<![0-9A-Za-z-])(" + HYPHEN_TEXT + ")|(?<![0-9A-Za-z])([A-Za-z]?\\d{3,9})"
    )
    private val PLAIN_CODE_RE = Regex("^[A-Za-z]?\\d{3,9}$")
    private val HYPHEN_PART_RE = Regex("^[A-Za-z0-9]{1,6}$")
    private val FOUR_DIGITS = Regex("^\\d{4}$")
    private val ONE_TWO_DIGITS = Regex("^\\d{1,2}$")

    private val ANCHOR_1 = Regex(
        "请?凭(?:取件码|取货码|取件号|包裹码|快件码|提货码|码)[^0-9A-Za-z]{0,3}([A-Za-z0-9-]{3,40})"
    )
    private val ANCHOR_2 = Regex("请凭[^0-9A-Za-z]{0,3}([A-Za-z0-9-]{3,40})")
    private val ANCHOR_3 = Regex("凭[^0-9A-Za-z]{0,3}([A-Za-z0-9-]{3,40})")

    private val COURIER_TABLE: List<Pair<Regex, String>> = listOf(
        Regex("丰巢|蜂巢") to "丰巢",
        Regex("菜鸟驿站|菜鸟") to "菜鸟驿站",
        Regex("速递易|中邮速递") to "速递易",
        Regex("京东|京喜") to "京东",
        Regex("顺丰|丰巢速运") to "顺丰",
        Regex("中通") to "中通",
        Regex("圆通") to "圆通",
        Regex("申通") to "申通",
        Regex("韵达") to "韵达",
        Regex("邮政|EMS|中邮") to "邮政",
        Regex("极兔") to "极兔",
        Regex("德邦") to "德邦"
    )

    private const val MAX_CODES_PER_TEXT = 6

    /**
     * 验证码专用：短信里「验证码 123456」「校验码：837291」这类。
     * 与取件码分开判，因为二者在原文里长得像、去处不同（验证码只留本机 10 分钟）。
     */
    private val VERIFY_CODE_RE = Regex(
        "(?:验证码|校验码|动态码|确认码|安全码|code)[^0-9A-Za-z]{0,6}([0-9]{4,8})",
        RegexOption.IGNORE_CASE
    )

    private data class KeywordHit(val keyword: String, val weight: Int, val start: Int, val end: Int)
    private data class Candidate(val value: String, val index: Int, val end: Int)
    private data class FoundCode(val code: String, val hitStart: Int?)

    /** 解析一条文本。空列表 = 不是取件通知。 */
    fun parse(text: String, eventTime: Long): List<InfoBoardItem> {
        val cleaned = stripWrappingQuotes(text)
        val full = toHalfWidth(cleaned)
        if (isBlacklistedMessage(full)) return emptyList()

        val hits = findKeywordHits(full)
        val codes = findCodes(full, hits)

        if (codes.isEmpty()) {
            if (hits.isEmpty()) return emptyList()
            return listOf(make("", highestHit(hits).keyword, cleaned, full, eventTime))
        }

        val highestKeyword = if (hits.isEmpty()) "" else highestHit(hits).keyword
        val out = ArrayList<InfoBoardItem>(codes.size)
        for (c in codes) {
            var keyword = highestKeyword
            if (c.hitStart != null) {
                val owners = hits.filter { it.start <= c.hitStart && c.hitStart - it.end <= 60 }
                if (owners.isNotEmpty()) keyword = highestHit(owners).keyword
            }
            if (keyword.isEmpty()) keyword = highestKeyword.ifEmpty { "取件码" }
            out.add(make(c.code, keyword, cleaned, full, eventTime))
        }
        return out
    }

    /** 从任意文本里抠验证码；抠不到返回 null。 */
    fun parseVerifyCode(text: String): String? {
        val full = toHalfWidth(stripWrappingQuotes(text))
        val m = VERIFY_CODE_RE.find(full) ?: return null
        val code = m.groupValues[1]
        // 落在手机号里就不是验证码
        if (PHONE_11.containsMatchIn(code)) return null
        if (code.length !in 4..8) return null
        return code
    }

    fun normalize(s: String): String {
        val half = toHalfWidth(s).replace(Regex("\\s+"), "")
        return half.lowercase().replace(Regex("[()（）\\s\\-.]"), "")
    }

    /** 清掉短信 App 自动加的外层引号（Google Messages 对【开头的正文会加）。 */
    fun stripWrappingQuotes(s: String): String {
        var t = s.trim()
        val pairs = listOf(
            '"' to '"',
            '\u201C' to '\u201D',
            '\u300C' to '\u300D',
            '\'' to '\''
        )
        var changed = true
        while (changed && t.length >= 2) {
            changed = false
            for ((open, close) in pairs) {
                if (t.first() == open && t.last() == close) {
                    t = t.substring(1, t.length - 1).trim()
                    changed = true
                }
            }
        }
        return t
    }

    fun detectCourier(text: String): String? {
        val full = toHalfWidth(text)
        for ((re, name) in COURIER_TABLE) {
            if (re.containsMatchIn(full)) return name
        }
        return null
    }

    fun toHalfWidth(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            when {
                cp in 0xFF01..0xFF5E -> sb.append((cp - 0xFEE0).toChar())
                cp == 0x3000 -> sb.append(' ')
                else -> sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    fun isHyphenCode(token: String): Boolean {
        if (!token.contains('-')) return false
        val parts = token.split('-')
        if (parts.size < 2 || parts.size > 4) return false
        if (!parts.all { HYPHEN_PART_RE.matches(it) }) return false
        // 裸日期 2024-06-15 会被字面量吃进来，排除掉
        if (parts.size == 3 &&
            FOUR_DIGITS.matches(parts[0]) &&
            ONE_TWO_DIGITS.matches(parts[1]) &&
            ONE_TWO_DIGITS.matches(parts[2])
        ) {
            return false
        }
        return true
    }

    private fun isPlainCode(token: String): Boolean = PLAIN_CODE_RE.matches(token)

    private fun scanCandidates(full: String): List<Candidate> {
        val out = ArrayList<Candidate>()
        var lastEnd = -1
        for (m in TOKEN_RE.findAll(full)) {
            val hyphen = m.groups[1]?.value
            val plain = m.groups[2]?.value
            val value = hyphen ?: plain ?: continue
            if (m.range.first < lastEnd) continue
            if (hyphen != null) {
                if (!isHyphenCode(value)) continue
            } else if (!isPlainCode(value)) {
                continue
            }
            out.add(Candidate(value, m.range.first, m.range.first + value.length))
            lastEnd = m.range.first + value.length
        }
        return out
    }

    private fun distanceTo(full: String, start: Int, end: Int, words: List<String>): Int {
        var best = Int.MAX_VALUE
        for (w in words) {
            var from = 0
            while (true) {
                val i = full.indexOf(w, from)
                if (i < 0) break
                val d = if (i + w.length <= start) start - (i + w.length) else i - end
                if (d < best) best = d
                from = i + 1
            }
        }
        return best
    }

    private fun afterShelfPrefix(full: String, start: Int): Boolean {
        val from = if (start - 10 > 0) start - 10 else 0
        val before = full.substring(from, start)
        for (m in SHELF_PREFIX.findAll(before)) {
            var i = m.range.last + 1
            while (i < before.length && (before[i] == '：' || before[i] == ':')) i++
            if (i == before.length) return true
        }
        return false
    }

    fun isRejectedValue(value: String, start: Int, full: String): Boolean {
        val end = start + value.length
        val digits = value.filter { it.isDigit() }
        val len = digits.length

        for (m in PHONE_11.findAll(full)) {
            if (start >= m.range.first && end <= m.range.last + 1) return true
        }
        for (m in PHONE_MASKED.findAll(full)) {
            if (start >= m.range.first && end <= m.range.last + 1) return true
        }
        val beforeTwo = full.substring(if (start - 2 > 0) start - 2 else 0, start)
        if (PHONE_PREFIX_TAIL.containsMatchIn(beforeTwo)) return true

        var runStart = start
        while (runStart > 0 && full[runStart - 1].isDigit()) runStart--
        var runEnd = end
        while (runEnd < full.length && full[runEnd].isDigit()) runEnd++
        if (runEnd - runStart >= 11 &&
            runStart < full.length &&
            (full[runStart].isDigit() || full[runStart] == '*')
        ) {
            return true
        }

        if (Regex("^20\\d{2}$").matches(digits) &&
            end < full.length && "年月日".indexOf(full[end]) >= 0
        ) {
            return true
        }

        val around = full.substring(
            if (start - 3 > 0) start - 3 else 0,
            minOf(full.length, end + 3)
        )
        if (SENSITIVE_AROUND.containsMatchIn(around) && !afterShelfPrefix(full, start)) return true

        if (len == 4 && (digits.startsWith("19") || digits.startsWith("20"))) return true
        if (RESERVED_NUMBERS.contains(digits)) return true
        if (distanceTo(full, start, end, listOf("运单号", "订单号", "快递单号", "快件号")) <= 6) return true
        if (Regex("^\\d{11,}$").matches(digits)) return true
        if (end < full.length && full[end] == '号') return true
        if (start > 0 && full[start - 1] == '*') return true
        if (end < full.length && full[end] == ':' && PURE_1_2_DIGITS.matches(digits)) return true

        val win8 = full.substring(
            if (start - 8 > 0) start - 8 else 0,
            minOf(full.length, end + 8)
        )
        if (win8.contains("尾号")) return true
        if (end < full.length && (full[end] == '格' || full[end] == '区')) return true
        if (start > 0 && (full[start - 1] == '格' || full[start - 1] == '区')) return true

        return false
    }

    private fun keep(full: String, c: Candidate): Boolean =
        !isRejectedValue(c.value, c.index, full)

    private fun gapIsSeparatorOnly(full: String, gapStart: Int, gapEnd: Int): Boolean {
        if (gapEnd <= gapStart) return true
        if (gapEnd - gapStart > 4) return false
        val gap = full.substring(gapStart, gapEnd)
        if (gap.any { it.isDigit() }) return false
        if (!CLUSTER_SEP.containsMatchIn(gap)) return false
        return gap.all {
            it == ',' || it == '，' || it == '、' || it == ';' || it == '；' || it.isWhitespace()
        }
    }

    private fun codesFromKeywordHit(
        full: String,
        hitStart: Int,
        hitEnd: Int,
        cands: List<Candidate>
    ): List<Candidate> {
        val winStart = if (hitStart - 20 > 0) hitStart - 20 else 0
        val limit = minOf(full.length, hitStart + 60)

        val after = ArrayList<Candidate>()
        var prevEnd = -1
        for (c in cands) {
            if (c.index < hitEnd || c.index >= limit) continue
            if (prevEnd < 0) {
                if (c.index - hitEnd > 3) continue
            } else if (!gapIsSeparatorOnly(full, prevEnd, c.index)) {
                continue
            }
            after.add(c)
            prevEnd = c.end
            if (after.size >= MAX_CODES_PER_TEXT) return after
        }
        if (after.isNotEmpty()) return after

        val before = ArrayList<Candidate>()
        for (c in cands) {
            if (c.end > hitStart || c.index < winStart) continue
            if (hitStart - c.end > 2) continue
            before.add(c)
            if (before.size >= MAX_CODES_PER_TEXT) break
        }
        return before
    }

    private fun codesFromAnchor(full: String, cands: List<Candidate>): List<Candidate> {
        val out = ArrayList<Candidate>()
        for (re in listOf(ANCHOR_1, ANCHOR_2, ANCHOR_3)) {
            for (m in re.findAll(full)) {
                val raw = m.groups[1]?.value ?: continue
                val rawStart = m.range.first + m.value.lastIndexOf(raw)
                var offset = 0
                for (seg in raw.split(CLUSTER_SEP)) {
                    val at = rawStart + offset
                    offset += seg.length + 1
                    if (seg.isEmpty()) continue
                    if (!isHyphenCode(seg) && !isPlainCode(seg)) continue
                    val cand = Candidate(seg, at, at + seg.length)
                    if (!keep(full, cand)) continue
                    out.add(cand)
                }
            }
        }
        return out
    }

    private fun isBlacklistedMessage(full: String): Boolean {
        if (STRONG_FEATURES.containsMatchIn(full)) return false
        if (BLACKLIST_VERIFY.containsMatchIn(full) && !full.contains("取件")) return true
        if (BLACKLIST_GENERIC.containsMatchIn(full)) return true
        if (BLACKLIST_CARRIER.containsMatchIn(full)) return true
        return false
    }

    private fun fallbackScored(full: String, cands: List<Candidate>): List<Candidate> {
        val scored = ArrayList<Pair<Candidate, Int>>()
        for (c in cands) {
            if (!keep(full, c)) continue
            val from = if (c.index - 30 > 0) c.index - 30 else 0
            val window = full.substring(from, minOf(full.length, c.end + 30))
            var score = 0
            if (ALL_KEYWORDS.any { window.contains(it) }) score += 2
            if (ACTION_WORDS.containsMatchIn(window)) score += 2
            if (c.value.contains('-')) score += 1
            if (Regex("^\\d{6,9}$").matches(c.value)) score += 1
            if (STRONG_FEATURES.containsMatchIn(window)) score += 1
            if (score >= 3) scored.add(c to score)
        }
        scored.sortWith(
            compareByDescending<Pair<Candidate, Int>> { it.second }.thenBy { it.first.index }
        )
        return scored.take(MAX_CODES_PER_TEXT).map { it.first }
    }

    private fun findCodes(full: String, hits: List<KeywordHit>): List<FoundCode> {
        val cands = scanCandidates(full)
        val collected = ArrayList<FoundCode>()
        val seen = HashSet<String>()

        fun push(code: String, hitStart: Int?) {
            val n = normalize(code)
            if (n.isEmpty() || seen.contains(n)) return
            seen.add(n)
            collected.add(FoundCode(code, hitStart))
        }

        for (h in hits) {
            for (c in codesFromKeywordHit(full, h.start, h.end, cands)) {
                push(c.value, h.start)
                if (collected.size >= MAX_CODES_PER_TEXT) return collected
            }
        }

        for (c in codesFromAnchor(full, cands)) {
            push(c.value, null)
            if (collected.size >= MAX_CODES_PER_TEXT) return collected
        }
        if (collected.isNotEmpty()) return collected

        for (c in fallbackScored(full, cands)) {
            push(c.value, null)
            if (collected.size >= MAX_CODES_PER_TEXT) break
        }
        return collected
    }

    private fun findKeywordHits(full: String): List<KeywordHit> {
        val raw = ArrayList<KeywordHit>()
        val verifyAllowed = VERIFY_HINTS.containsMatchIn(full)
        for (kw in ALL_KEYWORDS) {
            if (kw == "验证码" && !verifyAllowed) continue
            var from = 0
            while (true) {
                val i = full.indexOf(kw, from)
                if (i < 0) break
                raw.add(KeywordHit(kw, KEYWORD_WEIGHTS[kw] ?: 0, i, i + kw.length))
                from = i + 1
            }
        }
        raw.sortWith(compareBy({ it.start }, { -(it.end - it.start) }))
        val out = ArrayList<KeywordHit>()
        for (h in raw) {
            if (out.any { h.start < it.end && it.start < h.end }) continue
            out.add(h)
        }
        return out
    }

    private fun highestHit(hits: List<KeywordHit>): KeywordHit =
        hits.reduce { a, b -> if (b.weight > a.weight) b else a }

    private fun trimPunct(s: String?): String? {
        var t = (s ?: "").trim {
            it == '，' || it == ',' || it == '。' || it == '、' ||
                it == '；' || it == ';' || it == '：' || it == ':' || it.isWhitespace()
        }
        val close = t.indexOf(')')
        val open = t.indexOf('(')
        if (close >= 0) t = t.substring(0, close) else if (open >= 0) t = t.substring(0, open)
        t = t.trim {
            it == '，' || it == ',' || it == '。' || it == '、' ||
                it == '；' || it == ';' || it == '：' || it == ':' || it.isWhitespace()
        }
        return t.ifEmpty { null }
    }

    private fun extractStation(full: String): String? {
        Regex("(菜鸟驿站|丰巢|速递易|京东|顺丰)[(]([^)]{2,20})[)]").find(full)?.let {
            return trimPunct(it.groupValues[2])
        }
        Regex("(菜鸟驿站|丰巢|速递易|京东|顺丰)[^)，,。；;]{0,6}?[(]([^)]{2,20})[)]")
            .find(full)?.let { return trimPunct(it.groupValues[2]) }
        Regex("(?:快递超市|驿站|代收点|自提柜|快递柜|便利店|门卫|物业)[(]([^)]{2,20})[)]")
            .find(full)?.let { return trimPunct(it.groupValues[1]) }
        Regex("到(.{2,20}?)取件").find(full)?.let { return trimPunct(it.groupValues[1]) }
        Regex("请到(.{2,20}?)领取").find(full)?.let { return trimPunct(it.groupValues[1]) }
        return null
    }

    private fun extractExpireAt(full: String, eventTime: Long): Long? {
        val m1 = Regex("(\\d{1,3})\\s*小时内取件").find(full)
            ?: Regex("(\\d{1,3})小时内").find(full)
        if (m1 != null) {
            val n = m1.groupValues[1].toLongOrNull() ?: return null
            return eventTime + n * 3600_000L
        }
        val m2 = Regex("(\\d{1,2})月(\\d{1,2})日\\s*(\\d{1,2})?[:：]?(\\d{2})?前?").find(full)
        if (m2 != null) {
            val month = m2.groupValues[1].toIntOrNull() ?: return null
            val day = m2.groupValues[2].toIntOrNull() ?: return null
            val hour = m2.groupValues[3].ifEmpty { "23" }.toIntOrNull() ?: 23
            val minute = m2.groupValues[4].ifEmpty { "59" }.toIntOrNull() ?: 59
            val cal = java.util.Calendar.getInstance()
            cal.timeInMillis = eventTime
            cal.set(java.util.Calendar.MONTH, month - 1)
            cal.set(java.util.Calendar.DAY_OF_MONTH, day)
            cal.set(java.util.Calendar.HOUR_OF_DAY, hour)
            cal.set(java.util.Calendar.MINUTE, minute)
            cal.set(java.util.Calendar.SECOND, 59)
            cal.set(java.util.Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
        return null
    }

    private fun extractNote(full: String): String? {
        val cands = ArrayList<String>()
        for (m in Regex("(请)?(\\d{1,3})小时内取件|请及时取件|超时(将)?(退回|收费)").findAll(full)) {
            var start = m.range.first
            while (start > 0 && "，,。；;！!？?\n".indexOf(full[start - 1]) < 0) start--
            cands.add(full.substring(start, m.range.last + 1))
        }
        if (cands.isEmpty()) return null
        cands.sortByDescending { it.length }
        val best = cands[0]
        return if (best.length > 40) best.substring(0, 40) else best
    }

    private fun make(
        code: String,
        keyword: String,
        src: String,
        full: String,
        eventTime: Long
    ): InfoBoardItem = InfoBoardItem(
        code = code,
        keyword = keyword,
        courier = detectCourier(full),
        station = extractStation(full),
        note = extractNote(full),
        rawText = if (src.length > 300) src.substring(0, 300) else src,
        eventTime = eventTime,
        expireAt = extractExpireAt(full, eventTime)
    )
}

/** 短信接收器（SIM 轨，。 */
class AnzhiSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val parts = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (e: Exception) {
            Log.e(SMS_TAG, "PDU 解析失败: ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        if (parts.isNullOrEmpty()) return

        val grouped = parts
            .filter { !it.originatingAddress.isNullOrBlank() && !it.messageBody.isNullOrEmpty() }
            .groupBy { it.originatingAddress }

        grouped.forEach { (from, fragments) ->
            val body = fragments.joinToString("") { it.messageBody ?: "" }

            try {
                AnzhiManagerService.feedIncomingSms(context.applicationContext, from, body)
            } catch (e: Exception) {
                Log.e(SMS_TAG, "投递短信失败（from=$from）: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private companion object {
        const val SMS_TAG = "AnzhiSmsReceiver"
    }
}

