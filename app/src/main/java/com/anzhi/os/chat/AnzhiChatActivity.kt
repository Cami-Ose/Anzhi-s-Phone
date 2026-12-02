package com.anzhi.os.chat

import android.annotation.SuppressLint
import androidx.activity.ComponentActivity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.AnzhiManagerService
import com.anzhi.os.AnzhiSessionStore
import com.anzhi.os.AnzhiWakeManager
import com.anzhi.os.VpsConfig
import com.anzhi.os.action.ActionExecutor
import com.anzhi.os.cdp.*
import com.anzhi.os.ui.chat.*
import com.anzhi.os.ui.theme.AnzhiTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 安知聊天 Activity — Cami 长按电源键唤起的主聊天界面（Compose 版）。 */
class AnzhiChatActivity : ComponentActivity() {

    companion object {
        private const val TAG = "AnzhiChatActivity"

        /** UI 侧消息条数上限，与 getSessionHistoryJson 的 limit 保持一致。 */
        private const val MAX_UI_MESSAGES = 100

        fun launch(context: Context, sessionId: String? = null) {
            val intent = Intent(context, AnzhiChatActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (sessionId != null) {
                    putExtra("sessionId", sessionId)
                }
            }
            context.startActivity(intent)
        }
    }

    // ── 核心组件 ──

    private lateinit var sessionStore: AnzhiSessionStore
    private lateinit var auditLog: AnzhiAuditLog
    /** M2：手机 DS 执行器（VPS 工具调用 → 手机操作 → 结果回传），仅用于日志/后续扩展 */
    private var dsExecutor: DsExecutor? = null
    /** M3：当前正在显示的内容卡（全屏 html）。 */
    private var contentDialog: android.app.Dialog? = null
    private lateinit var brainProvider: VpsBrainProvider
    private lateinit var chatSession: AnzhiChatSession

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // ── Compose 状态 ──

    private val _chatState = MutableStateFlow(ChatState())

    // ── 电池 ──

    private var batteryLevel = 50

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                val pct = level * 100 / scale
                batteryLevel = pct
                val charging = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    .let {
                        it == BatteryManager.BATTERY_STATUS_CHARGING ||
                            it == BatteryManager.BATTERY_STATUS_FULL
                    }

                _chatState.update { s ->
                    s.copy(batteryPercent = pct, batteryCharging = charging)
                }
            }
        }
    }

    // ── Activity 生命周期 ──

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "安知聊天 Activity 启动（Compose）")

        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        initInfrastructure()

        initBrain()

        val sessionId = intent.getStringExtra("sessionId")
        initChatSession(sessionId)

        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        syncNetworkState()

        refreshVpsConfigured()

        // ── Compose 内容 ──
        setContent {
            AnzhiTheme {
                ChatScreen(
                    state = _chatState.collectAsState().value,
                    onSendMessage = this::onSendMessage,
                    onTextChange = this::onTextChange,
                    onSwitchSession = this::onSwitchSession,
                    onNewSession = this::onNewSession,
                    onToggleSidebar = { toggleSidebar() },
                    onOpenSettings = {
                        startActivity(android.content.Intent(this,
                            com.anzhi.os.ui.settings.VpsSettingsActivity::class.java))
                    },
                    onClose = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshVpsConfigured()

        syncNetworkState()
    }

    /** singleTask 复用实例：唤醒通知点击走这条，把安知那句话接进聊天 */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)

        val text = intent.getStringExtra(AnzhiWakeManager.EXTRA_WAKE_TEXT)
        if (intent.getBooleanExtra(AnzhiWakeManager.EXTRA_FROM_WAKE, false) && !text.isNullOrBlank()) {
            Log.i(TAG, "唤醒通知点进来了，把安知那句话放进聊天: ${text.take(50)}")
            addAnzhiMessage(text)
        }
    }

    /** 读一次真实的 WiFi / 勿扰状态。 */
    private fun syncNetworkState() {
        val wifi = try {
            (applicationContext.getSystemService(Context.WIFI_SERVICE)
                as? android.net.wifi.WifiManager)?.isWifiEnabled ?: false
        } catch (e: Exception) {
            Log.w(TAG, "读 WiFi 状态失败: ${e.javaClass.simpleName} ${e.message}")
            false
        }
        val dnd = try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            val filter = nm?.currentInterruptionFilter
            filter != null && filter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
        } catch (e: Exception) {
            Log.w(TAG, "读勿扰状态失败: ${e.javaClass.simpleName} ${e.message}")
            false
        }
        _chatState.update { s -> s.copy(wifiOn = wifi, dndOn = dnd) }
    }

    /** 引导条的可见性：网关地址与令牌都非空才算"已接入"。 */
    private fun refreshVpsConfigured() {
        val configured = com.anzhi.os.VpsConfig.apiUrl(this).isNotBlank() &&
            com.anzhi.os.VpsConfig.apiToken(this).isNotBlank()
        _chatState.update { s -> s.copy(vpsConfigured = configured) }
    }

    override fun onDestroy() {
        Log.i(TAG, "安知聊天 Activity 销毁")

        contentDialog?.dismiss()
        scope.cancel()
        chatSession.destroy()
        brainProvider.shutdown()

        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_POWER) {
            Log.i(TAG, "电源键长按 → 已唤起聊天")
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    // ── 初始化 ──

    private fun initInfrastructure() {
        sessionStore = AnzhiSessionStore(this)
        auditLog = AnzhiAuditLog(this)
    }

    private fun initBrain() {
        if (com.anzhi.os.VpsConfig.apiToken(this).isBlank()) {
            Log.w(TAG, "VPS 接口令牌为空：聊天将无法回复，去 聊天页侧栏「接入」填写")
        } else {

            Log.i(
                TAG,
                "VPS 接入已配置：token=${com.anzhi.os.VpsConfig.apiToken(this).length} 字符，" +
                    "url=${com.anzhi.os.VpsConfig.apiUrl(this).length} 字符"
            )
        }

        val actionExecutor = ActionExecutor(
            context = this,
            displayId = 0,
            onSpeak = { text, voice, emotion ->

                Log.i(TAG, "安知说话(DS): $text (voice=$voice, emotion=$emotion)")

                scope.launch(Dispatchers.Main) {
                    try {
                        addAnzhiMessage(text)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "speak 渲染失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
            }
        )
        val dsExecutor = DsExecutor(
            context = this,
            actionExecutor = actionExecutor,
            onPopContent = { title, text, html ->
                scope.launch(Dispatchers.Main) {
                    try {
                        showContentCard(title, text, html)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "内容卡弹出失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
                    }
                }
            }
        )
        this.dsExecutor = dsExecutor

        brainProvider = VpsBrainProvider(
            baseUrl = { com.anzhi.os.VpsConfig.apiUrl(this@AnzhiChatActivity) },
            apiToken = { com.anzhi.os.VpsConfig.apiToken(this@AnzhiChatActivity) },
            executor = dsExecutor,
            appContext = this@AnzhiChatActivity
        )
    }

    private fun initChatSession(sessionId: String?) {
        chatSession = AnzhiChatSession(
            context = this,
            sessionStore = sessionStore,
            brainProvider = brainProvider,
            scope = scope
        )

        chatSession.initSession(sessionId)

        chatSession.onStateChanged = { state ->
            _chatState.update { s ->
                when (state) {
                    AnzhiChatSession.ChatState.LOCKED ->
                        s.copy(status = ChatStatus.LOCKED, inputLocked = true)
                    AnzhiChatSession.ChatState.IDLE ->
                        s.copy(status = ChatStatus.IDLE, inputLocked = false)
                    AnzhiChatSession.ChatState.THINKING ->
                        s.copy(status = ChatStatus.THINKING, inputLocked = true)

                    AnzhiChatSession.ChatState.DISCONNECTED ->
                        s.copy(status = ChatStatus.DISCONNECTED)

                    AnzhiChatSession.ChatState.REPLYING -> s

                    AnzhiChatSession.ChatState.SEARCHING ->
                        s.copy(status = ChatStatus.THINKING, inputLocked = true)
                }
            }
        }

        chatSession.onReplyReceived = { anzhiReply, camiText ->

            if (camiText.isNotBlank()) {
                addUserMessage(camiText)
            }

            addAnzhiMessage(anzhiReply)

            _chatState.update { s ->
                s.copy(inputLocked = false, status = ChatStatus.IDLE)
            }
        }

        loadHistory()
    }

    // ── Compose 交互回调 ──

    private fun onSendMessage() {
        val text = _chatState.value.inputText.trim()
        if (text.isBlank()) return

        if (chatSession.isBusy()) {
            addSystemMessage("上一条还在等安知回复，等它回来再发～")
            return
        }

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) != true) {
            addSystemMessage("手机现在没有网络（WiFi 未连接）——先在系统设置里连上网络，再发一次")
            return
        }

        Log.d(TAG, "发送消息: ${text.take(50)}...")

        scope.launch {
            try {

                val snapshotSource = SnapshotSource(
                    minutesSinceLastChat = estimateMinutesSinceLastChat(),

                    location = "未知",
                    foregroundApp = "",
                    screenOn = true,
                    battery = batteryLevel,
                    weather = null,
                    upcomingCalendar = emptyList(),
                    mood = null
                )

                _chatState.update { s ->
                    s.copy(
                        inputText = "",
                        inputLocked = true,
                        status = ChatStatus.THINKING
                    )
                }

                val result = chatSession.processMessage(text, snapshotSource)

                if (result == null) {
                    failTurnAndRestoreDraft(text, null)
                } else {

                    AnzhiManagerService.feedCamiChatted(this@AnzhiChatActivity)
                }

            } catch (e: kotlinx.coroutines.CancellationException) {

                throw e
            } catch (e: Exception) {
                Log.e(TAG, "处理消息异常: ${e.message}", e)

                failTurnAndRestoreDraft(text, e)
            }
        }
    }

    /** 这一轮失败的统一收尾：解锁输入框、把原文放回去、并告诉她发生了什么。 */
    private fun failTurnAndRestoreDraft(text: String, cause: Throwable?) {
        _chatState.update { s ->
            s.copy(
                inputText = restoreDraftIfEmpty(s.inputText, text),
                inputLocked = false,
                status = ChatStatus.IDLE
            )
        }
        val reason = when {
            cause != null -> "出错了（${cause.javaClass.simpleName}）"
            !_chatState.value.vpsConfigured -> "还没接上大脑——网关地址和令牌尚未填全"
            else -> "安知暂时无法回复"
        }
        addSystemMessage("$reason。刚才那段话放回输入框了")
    }

    /** 把发失败的那段话放回输入框，**不动她已经重新打的字**。 */
    private fun restoreDraftIfEmpty(current: String, original: String): String =
        if (current.isBlank()) original else current

    private fun onTextChange(text: String) {
        _chatState.update { s -> s.copy(inputText = text) }
    }

    private fun onSwitchSession(sessionId: String) {
        Log.i(TAG, "切换到会话: $sessionId")
        val historyJson = chatSession.switchSession(sessionId)

        val parsed = parseHistoryFromJson(historyJson)

        _chatState.update { s ->
            s.copy(
                currentSessionId = sessionId,
                messages = parsed,
                sidebarOpen = false
            )
        }
    }

    private fun onNewSession() {
        Log.i(TAG, "新建会话")
        chatSession.destroy()
        chatSession.initSession(null)
        _chatState.update { s ->
            s.copy(
                messages = emptyList(),
                currentSessionId = chatSession.getSessionId(),
                sidebarOpen = false
            )
        }
    }

    /** 开合侧栏。 */
    private fun toggleSidebar() {
        if (_chatState.value.sidebarOpen) {
            _chatState.update { s -> s.copy(sidebarOpen = false) }
            return
        }

        val sessions = loadSessionsFromStore()
        _chatState.update { s ->

            if (s.sidebarOpen) s else s.copy(sidebarOpen = true, sessions = sessions)
        }
    }

    // ── 消息管理 ──

    /** 追加一条消息；超过 MAX_UI_MESSAGES 丢最老的（与载入侧 limit 一致）。 */
    private fun appendMessage(msg: ChatMessage) {
        _chatState.update { s ->
            val merged = s.messages + msg
            s.copy(
                messages = if (merged.size > MAX_UI_MESSAGES) {
                    merged.takeLast(MAX_UI_MESSAGES)
                } else merged
            )
        }
    }

    private fun addUserMessage(text: String) {
        appendMessage(
            ChatMessage(
                id = "msg_${UUID.randomUUID()}_user",
                role = MessageRole.USER,
                content = text
            )
        )
    }

    private fun addAnzhiMessage(text: String) {
        appendMessage(
            ChatMessage(
                id = "msg_${UUID.randomUUID()}_anzhi",
                role = MessageRole.ANZHI,
                content = text
            )
        )
    }

    private fun addSystemMessage(text: String) {
        appendMessage(
            ChatMessage(
                id = "msg_${UUID.randomUUID()}_sys",
                role = MessageRole.SYSTEM,
                content = text
            )
        )
    }

    /** 从 JSON 解析历史消息。 */
    private fun parseHistoryFromJson(json: String): List<ChatMessage> {
        try {
            val arr = JSONArray(json)
            val list = mutableListOf<ChatMessage>()
            for (i in 0 until arr.length()) {

                val obj = arr.optJSONObject(i) ?: continue

                val role = obj.optString("role", "")
                val content = obj.optString("content", "")

                val id = "hist_$i"
                list.add(ChatMessage(
                    id = id,
                    role = when (role) {
                        "user" -> MessageRole.USER
                        "assistant" -> MessageRole.ANZHI
                        else -> MessageRole.SYSTEM
                    },
                    content = content
                ))
            }
            return list
        } catch (e: Exception) {
            Log.w(TAG, "解析历史消息异常: ${e.message}")
            return emptyList()
        }
    }

    private fun loadHistory() {
        val historyJson = chatSession.loadHistory()
        val messages = parseHistoryFromJson(historyJson)
        _chatState.update { s ->
            s.copy(
                messages = messages,
                currentSessionId = chatSession.getSessionId()
            )
        }
    }

    private fun loadSessionsFromStore(): List<ChatSessionInfo> {
        return try {
            val sessions = sessionStore.listSessions(0, 20)
            sessions.map { s ->
                ChatSessionInfo(
                    sessionId = s.sessionId,
                    title = s.title,
                    updatedAt = s.updatedAt,
                    messageCount = s.messageCount
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "加载会话列表异常: ${e.message}")
            emptyList()
        }
    }

    // ── 辅助 ──

    /** M3 pop_content：全屏渲染安知写的 html。 */
    private fun showContentCard(title: String?, text: String?, html: String?) {
        if (isFinishing || isDestroyed) {
            Log.w(TAG, "聊天页正在关闭，内容卡丢弃：${title?.take(20)}")
            return
        }
        val htmlBody = html?.takeIf { it.isNotBlank() }
        if (htmlBody == null && title.isNullOrBlank() && text.isNullOrBlank()) return
        try {
            contentDialog?.dismiss()

            val density = resources.displayMetrics.density
            fun dp(v: Int) = (density * v).toInt()
            val matchParent = android.widget.LinearLayout.LayoutParams.MATCH_PARENT

            val dialog = android.app.Dialog(this)
            dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)

            val card = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setBackgroundColor(android.graphics.Color.WHITE)
                setPadding(dp(18), dp(12), dp(18), dp(6))
            }

            title?.takeIf { it.isNotBlank() }?.let { t ->
                card.addView(android.widget.TextView(this).apply {
                    this.text = t
                    textSize = 19f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(android.graphics.Color.parseColor("#202124"))
                    setPadding(0, 0, 0, dp(10))
                })
            }

            var webView: android.webkit.WebView? = null
            if (htmlBody != null) {
                val rendered = htmlWithViewport(htmlBody)
                val wv = android.webkit.WebView(this).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(matchParent, 0, 1f)
                    setBackgroundColor(android.graphics.Color.WHITE)
                    settings.apply {
                        javaScriptEnabled = true

                        domStorageEnabled = true

                        useWideViewPort = true
                        loadWithOverviewMode = true
                        textZoom = 100
                        allowFileAccess = false
                        allowContentAccess = false
                    }
                    webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: android.webkit.WebView,
                            request: android.webkit.WebResourceRequest
                        ): Boolean {
                            view.loadUrl(request.url.toString())
                            return true
                        }
                    }
                    loadDataWithBaseURL(null, rendered, "text/html", "UTF-8", null)
                }
                webView = wv
                card.addView(wv)
            } else {
                card.addView(android.widget.ScrollView(this).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(matchParent, 0, 1f)
                    addView(android.widget.TextView(this@AnzhiChatActivity).apply {
                        this.text = text.orEmpty()
                        textSize = 15f
                        setTextColor(android.graphics.Color.parseColor("#3c4043"))
                        setLineSpacing(0f, 1.2f)
                        setPadding(0, 0, 0, dp(8))
                    })
                })
            }

            card.addView(android.widget.Button(this).apply {
                this.text = "关闭"
                setOnClickListener { dialog.dismiss() }
            })

            dialog.setContentView(card)
            dialog.window?.let { w ->
                val params = w.attributes
                params.width = matchParent
                params.height = android.view.WindowManager.LayoutParams.MATCH_PARENT
                w.attributes = params
                w.setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(android.graphics.Color.WHITE)
                )
            }
            dialog.setOnDismissListener {
                if (contentDialog === dialog) contentDialog = null
                webView?.let { wv ->
                    (wv.parent as? android.view.ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
            }
            dialog.show()
            contentDialog = dialog
        } catch (e: Exception) {
            Log.w(TAG, "弹内容卡片失败: ${e.message}")
        }
    }

    /** 安知给的 html 常常是裸片段，或按桌面 1280px 写的整页。 */
    private fun htmlWithViewport(html: String): String {
        if (html.contains("name=\"viewport\"") || html.contains("name='viewport'")) return html
        val meta = "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">"
        val headTag = html.indexOf("<head", ignoreCase = true)
        if (headTag >= 0) {
            val gt = html.indexOf('>', headTag)
            if (gt >= 0) return html.substring(0, gt + 1) + meta + html.substring(gt + 1)
        }
        return meta + html
    }

    /** 距上次聊天过了多少分钟。 */
    private fun estimateMinutesSinceLastChat(): Int {
        val lastTime = sessionStore.lastActivityAt(0) ?: return 0
        val minutes = ((System.currentTimeMillis() - lastTime) / 60_000).toInt()

        return minutes.coerceAtLeast(0)
    }
}
