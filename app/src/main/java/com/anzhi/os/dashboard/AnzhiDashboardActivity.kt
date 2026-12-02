package com.anzhi.os.dashboard

import androidx.activity.ComponentActivity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Bundle
import android.util.Log
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.AnzhiLockScreenBridge
import com.anzhi.os.AnzhiManagerService
import com.anzhi.os.AnzhiDrawerProvider
import com.anzhi.os.ui.components.TempCardData
import com.anzhi.os.ui.dashboard.*
import com.anzhi.os.ui.drawer.AppItem
import com.anzhi.os.ui.theme.AnzhiTheme
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Calendar
import java.util.UUID

/** 安知仪表盘 — 主界面 Activity（Compose 版）。 */
class AnzhiDashboardActivity : ComponentActivity() {

    companion object {
        private const val TAG = "AnzhiDashboard"

        /** 临时卡片自动消失的时长（对齐锁屏瞬态的 3.5 秒量级，但卡片要让人读得完一句话） */
        private const val TEMP_CARD_AUTO_DISMISS_MS = 8_000L

        /**
         * 仪表盘组件顺序的默认值与白名单（`DashboardScreen` 里 `when (widgetId)` 只认这几个）。
         *
         * ⚠️ 这里同时是**白名单**：`loadLayoutPreference()` 会把不在表里的 id 直接滤掉，
         * 新组件只加在 `DashboardState.widgetOrder` 的默认值上、漏了这一行 ⇒ 永远上不了屏。
         */
        private val DEFAULT_WIDGET_ORDER =
            listOf("greeting", "infoboard", "weather", "messages", "calendar", "todos", "tempcard")

        fun launch(context: Context) {
            val intent = Intent(context, AnzhiDashboardActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            context.startActivity(intent)
        }
    }

    // ── 核心组件 ──

    private lateinit var lockScreenBridge: AnzhiLockScreenBridge
    private lateinit var drawerProvider: AnzhiDrawerProvider
    private lateinit var auditLog: AnzhiAuditLog
    private lateinit var deviceId: String

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var refreshJob: Job? = null

    // ── 统一状态 ──

    private val _state = MutableStateFlow(DashboardState())
    val state: StateFlow<DashboardState> = _state.asStateFlow()

    private lateinit var gestureDetector: GestureDetector

    // ── 数据 ──

    /** 抽屉里的应用列表。 */
    private var drawerApps: List<AppItem> by mutableStateOf(emptyList())

    /** 安知覆盖的问候文字（null = 用系统默认问候） */
    @Volatile
    private var anzhiGreetingOverride: String? = null

    private val tempCards = mutableListOf<TempCardData>()

    private var layoutOrder: List<String> = DEFAULT_WIDGET_ORDER

    // ── 安知 speak（唤醒链路 → 卡片） ──

    private val speakReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val text = intent.getStringExtra(AnzhiManagerService.EXTRA_SPEAK_TEXT) ?: return
            onAnzhiSpeak(
                text,
                intent.getBooleanExtra(AnzhiManagerService.EXTRA_SPEAK_EMERGENCY, false)
            )
        }
    }

    // ── 电池 ──

    private var batteryPercent = 50
    private var batteryCharging = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                batteryPercent = (level * 100 / scale)
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)

            batteryCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
            updateSystemState()
        }
    }

    // ── Activity 生命周期 ──

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(TAG, "安知仪表盘启动（Compose）")

        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        initInfrastructure()

        initGestureDetector()

        registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        registerReceiver(
            speakReceiver,
            IntentFilter(AnzhiManagerService.ACTION_ANZHI_SPEAK),
            Context.RECEIVER_NOT_EXPORTED
        )

        // ── Compose 内容 ──
        setContent {
            AnzhiTheme {
                DashboardScreen(
                    state = _state.collectAsState().value,
                    onTogglePanel = this::onTogglePanel,
                    onDismissTempCard = this::onDismissTempCard,
                    onLaunchApp = this::onLaunchApp,
                    drawerApps = this@AnzhiDashboardActivity.drawerApps,
                    onBrightnessChange = this::onBrightnessChange,
                    onVolumeChange = this::onVolumeChange,
                    onToggleWifi = this::onToggleWifi,
                    onToggleDnd = this::onToggleDnd,
                    onToggleFlashlight = this::onToggleFlashlight,
                    onToggleAutoRotate = this::onToggleAutoRotate,
                    onConsumeInfoBoard = this::onConsumeInfoBoard
                )
            }
        }

        refreshDrawerApps()
    }

    override fun onResume() {
        super.onResume()
        refreshDashboardData()
        refreshInfoBoard()
        refreshFeeds()

        startPeriodicRefresh()
    }

    override fun onPause() {
        refreshJob?.cancel()
        refreshJob = null
        super.onPause()
    }

    override fun onDestroy() {
        Log.i(TAG, "仪表盘销毁")
        scope.cancel()
        try { unregisterReceiver(batteryReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(speakReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    // ── 触摸事件 ──

    override fun onTouchEvent(event: MotionEvent?): Boolean {
        event?.let { gestureDetector.onTouchEvent(it) }
        return super.onTouchEvent(event)
    }

    override fun onKeyLongPress(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_POWER) {
            Log.i(TAG, "电源键长按 → 唤起聊天")
            openChat()
            return true
        }
        return super.onKeyLongPress(keyCode, event)
    }

    // ── 初始化 ──

    private fun initInfrastructure() {
        deviceId = android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: ""

        lockScreenBridge = AnzhiLockScreenBridge.getInstance(this)
        drawerProvider = AnzhiDrawerProvider(this)
        auditLog = AnzhiAuditLog(this)

        layoutOrder = loadLayoutPreference()
        auditLog.log("dashboard_start", "仪表盘启动（Compose）")

        refreshDashboardData()
    }

    private fun initGestureDetector() {
        gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(
                e1: MotionEvent?,
                e2: MotionEvent,
                velocityX: Float,
                velocityY: Float
            ): Boolean {
                if (e1 != null) {
                    val dy = e2.y - e1.y
                    val dx = e2.x - e1.x
                    if (dy > 200 && Math.abs(dy) > Math.abs(dx) * 1.5) {
                        Log.i(TAG, "下滑手势 → 返回桌面")
                        finish()
                        return true
                    }

                    if (dy < -200 && Math.abs(dy) > Math.abs(dx) * 1.5) {
                        Log.i(TAG, "上滑手势 → 控制面板")
                        onTogglePanel(ActivePanel.CONTROL)
                        return true
                    }

                    if (dx > 200 && Math.abs(dx) > Math.abs(dy) * 1.5) {
                        Log.i(TAG, "右滑手势 → 应用抽屉")
                        onTogglePanel(ActivePanel.DRAWER)
                        return true
                    }

                    if (dx < -200 && Math.abs(dx) > Math.abs(dy) * 1.5) {
                        Log.i(TAG, "左滑手势 → 聊天")
                        openChat()
                        return true
                    }
                }
                return false
            }
        })
    }

    private fun startPeriodicRefresh() {
        if (refreshJob != null) return
        refreshJob = scope.launch {
            while (isActive) {
                delay(60_000L)

                try {
                    refreshDashboardData()
                    refreshInfoBoard()
                    refreshFeeds()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "定时刷新失败（下轮继续）: ${e.javaClass.simpleName} ${e.message}")
                }
            }
        }
    }

    // ── 状态更新 ──

    /** 刷新全部仪表盘数据 → 更新 StateFlow */
    private fun refreshDashboardData() {
        val now = Calendar.getInstance()

        val time = String.format(java.util.Locale.US, "%02d:%02d",
            now.get(Calendar.HOUR_OF_DAY),
            now.get(Calendar.MINUTE))
        val days = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
        val dayOfWeek = days[now.get(Calendar.DAY_OF_WEEK) - 1]
        val date = "${now.get(Calendar.YEAR)}年${now.get(Calendar.MONTH) + 1}月${now.get(Calendar.DAY_OF_MONTH)}日"

        _state.update { s ->
            s.copy(
                time = time,
                dayOfWeek = dayOfWeek,
                date = date,
                greetingOverride = anzhiGreetingOverride,
                batteryPercent = batteryPercent,
                batteryCharging = batteryCharging,
                tempCards = synchronized(tempCards) { tempCards.toList() },
                widgetOrder = layoutOrder
            )
        }
    }

    /** 重扫抽屉列表。七个 PWA 排在最前面 —— 它们是安知自己的页面，比装进来的 App 更该顺手。 */
    private fun refreshDrawerApps() {
        scope.launch {
            val scanned = try {
                withContext(Dispatchers.IO) {
                    val pwa = com.anzhi.os.pwa.AnzhiPwaActivity.drawerEntries()
                        .map { (pkg, label) -> AppItem(pkg, label, 0) }
                    pwa + drawerProvider.orderedAppsForUi().map { AppItem(it.packageName, it.name, 0) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "读取抽屉应用列表失败（保留上一次）: ${e.javaClass.simpleName} ${e.message}")
                return@launch
            }
            drawerApps = scanned
        }
    }

    /** 更新系统状态（电池、WiFi 等不依赖数据刷新的字段） */
    private fun updateSystemState() {
        _state.update { s ->
            s.copy(
                batteryPercent = batteryPercent,
                batteryCharging = batteryCharging
            )
        }
    }

    // ── 面板切换 ──

    private fun onTogglePanel(panel: ActivePanel) {
        _state.update { s ->
            s.copy(
                activePanel = if (s.activePanel == panel) ActivePanel.NONE else panel
            )
        }

        if (panel == ActivePanel.CONTROL) syncSystemToggles()

        if (panel == ActivePanel.DRAWER) refreshDrawerApps()
    }

    // ── 公开 API：外部推送（供 AnzhiManagerService 回调） ──

    /** 安知 speak action → 仪表盘消息卡片 + 锁屏文字。 */
    fun onAnzhiSpeak(text: String, isEmergency: Boolean) {
        Log.i(TAG, "安知说话: ${text.take(100)}")

        addTempCard(
            title = if (isEmergency) "安知（紧急）" else "安知",
            text = text,
            priority = if (isEmergency) "emergency" else "normal",
            autoDismiss = true
        )

        lockScreenBridge.setPersistentMessage(text)

        lockScreenBridge.showTransient(text)
    }

    /** 添加临时卡片——突发事件/安知 speak/一次性提醒。 */
    fun addTempCard(
        title: String,
        text: String,
        priority: String = "normal",
        autoDismiss: Boolean = true
    ) {
        val card = TempCardData(

            id = "card_${UUID.randomUUID()}",
            title = title,
            text = text,
            priority = priority,
            autoDismiss = autoDismiss
        )

        val snapshot = synchronized(tempCards) {
            if (tempCards.size >= 10) {
                tempCards.removeAt(0)
            }
            tempCards.add(card)
            tempCards.toList()
        }

        _state.update { s ->
            s.copy(
                tempCards = snapshot,
                tempCard = card  
            )
        }

        if (autoDismiss) {
            scope.launch {
                delay(TEMP_CARD_AUTO_DISMISS_MS)

                removeTempCard { it.id == card.id }
            }
        }
    }

    /** 从列表里摘掉一张卡，并把「当前显示」退回剩下最后一张。 */
    private fun removeTempCard(match: (TempCardData) -> Boolean): TempCardData? {

        val result = synchronized(tempCards) {
            val idx = tempCards.indexOfLast(match)
            if (idx < 0) {
                null
            } else {
                val r = tempCards.removeAt(idx)
                Triple(r, tempCards.toList(), tempCards.lastOrNull())
            }
        } ?: return null
        _state.update { s ->
            s.copy(tempCards = result.second, tempCard = result.third)
        }
        return result.first
    }

    /** 安知覆写问候文字。 */
    fun setGreetingOverride(text: String?) {
        anzhiGreetingOverride = text
        _state.update { s -> s.copy(greetingOverride = text) }
    }

    // ── 数据 setter：以下 7 个全部零调用方，见类头说明 ──

    fun setWeatherData(
        condition: String, temp: Int,
        high: Int, low: Int, icon: String
    ) {
        _state.update { s ->
            s.copy(
                weather = WeatherData(
                    condition = condition,
                    temp = temp,
                    high = high,
                    low = low,
                    icon = icon,
                    available = true
                )
            )
        }
    }

    fun setMessages(messages: List<MessageItem>) {
        _state.update { s -> s.copy(messages = messages, messagesLoaded = true) }
    }

    fun setCalendar(events: List<CalendarEvent>) {
        _state.update { s -> s.copy(calendar = events, calendarLoaded = true) }
    }

    fun setTodos(todos: List<TodoItem>) {
        _state.update { s -> s.copy(todos = todos, todosLoaded = true) }
    }

    /** 记事板 + 日历：两个都走 IO 线程，各自独立 —— 一个读不到不该拖住另一个。 */
    private fun refreshFeeds() {
        scope.launch {
            try {
                val todos = withContext(Dispatchers.IO) {
                    DashboardFeeds.fetchNotepad(this@AnzhiDashboardActivity)
                }
                setTodos(todos)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "记事板没读到: ${e.javaClass.simpleName} ${e.message}")
            }

            try {
                val events = withContext(Dispatchers.IO) {
                    DashboardFeeds.readCalendar(this@AnzhiDashboardActivity)
                }
                setCalendar(events)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "日历没读到: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    /** 刷新信息板（取件码 / 验证码）。 */
    fun refreshInfoBoard() {
        try {
            val raw = AnzhiManagerService.readInfoBoard(this)
            val entries = raw.mapNotNull { o ->
                val code = o.optString("code")
                if (code.isBlank()) return@mapNotNull null
                InfoBoardEntry(
                    kind = o.optString("kind"),
                    code = code,
                    keyword = o.optString("keyword"),
                    courier = o.optString("courier").takeIf { it.isNotBlank() },
                    station = o.optString("station").takeIf { it.isNotBlank() },
                    note = o.optString("note").takeIf { it.isNotBlank() },
                    minutesAgo = o.optLong("minutes_ago"),
                    expiresInMin = o.optLong("expires_in_min")
                )
            }
            _state.update { s -> s.copy(infoBoard = entries) }
        } catch (e: Exception) {
            Log.w(TAG, "刷新信息板失败: ${e.message}")
        }
    }

    /** 她点了某条的复制按钮：标为已用并刷新。 */
    private fun onConsumeInfoBoard(entry: InfoBoardEntry) {
        try {
            AnzhiManagerService.consumeInfoBoardItem(this, entry.kind, entry.code)
        } catch (e: Exception) {
            Log.w(TAG, "标记信息板条目失败: ${e.message}")
        }
        refreshInfoBoard()
    }

    fun setWifiOn(on: Boolean) {
        _state.update { s -> s.copy(wifiOn = on) }
    }

    fun setDndOn(on: Boolean) {
        _state.update { s -> s.copy(dndOn = on) }
    }

    fun setLocation(text: String) {
        _state.update { s -> s.copy(location = text) }
    }

    // ── 内部回调（Compose → Activity） ──

    private fun onDismissTempCard() {

        val removed = removeTempCard { true }

        if (removed != null && removed.title.startsWith("安知")) {
            AnzhiManagerService.feedCamiDismissedCard()
        }
    }

    private fun onLaunchApp(packageName: String) {
        // 七个 PWA 走自己的壳；不是我们的包名才当普通 App 处理
        if (com.anzhi.os.pwa.AnzhiPwaActivity.launchFromDrawer(this, packageName)) return
        try {
            val intent = packageManager.getLaunchIntentForPackage(packageName)
            if (intent != null) {
                startActivity(intent)
            } else {
                Log.w(TAG, "无法打开 App: $packageName")
            }
        } catch (e: Exception) {
            Log.e(TAG, "打开 App 异常: $packageName — ${e.message}")
        }
    }

    /** 亮度：`window.attributes.screenBrightness` 只管**这个窗口**，一退出就打回系统值 */
    private fun onBrightnessChange(value: Int) {
        val v = value.coerceIn(0, 100)
        _state.update { s -> s.copy(brightness = v) }
        try {
            val lp = window.attributes
            lp.screenBrightness = v / 100f
            window.attributes = lp
        } catch (e: Exception) {
            Log.w(TAG, "调亮度失败（仅影响本窗口）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 音量：`STREAM_MUSIC` 是"媒体音量"，与面板上那个音乐控件同一条流。 */
    private fun onVolumeChange(value: Int) {
        val v = value.coerceIn(0, 100)
        _state.update { s -> s.copy(volume = v) }
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            if (max <= 0) return
            am.setStreamVolume(
                android.media.AudioManager.STREAM_MUSIC,
                (v * max / 100f).toInt().coerceIn(0, max),
                0
            )
        } catch (e: Exception) {
            Log.w(TAG, "调音量失败: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** WiFi：`setWifiEnabled` 在 Android 10+ 对普通应用已停用，本机是系统应用 + pr… */
    private fun onToggleWifi(on: Boolean) {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            val ok = wm?.setWifiEnabled(on)
            if (ok == true) {
                _state.update { s -> s.copy(wifiOn = on) }
            } else {

                Log.w(TAG, "WiFi 切换没生效（返回 $ok），开关保持原状态")
            }
        } catch (e: Exception) {
            Log.w(TAG, "WiFi 切换失败: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 勿扰：`setInterruptionFilter` 要 `ACCESS_NOTIFICATION_POLICY`… */
    private fun onToggleDnd(on: Boolean) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
                ?: return
            if (!nm.isNotificationPolicyAccessGranted) {
                Log.w(TAG, "没有勿扰策略访问权，开关保持原状态")
                return
            }
            val target = if (on) {
                android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY
            } else {
                android.app.NotificationManager.INTERRUPTION_FILTER_ALL
            }
            nm.setInterruptionFilter(target)

            val current = nm.currentInterruptionFilter
            val applied = current != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
            if (applied == on) {
                _state.update { s -> s.copy(dndOn = on) }
            } else {
                Log.w(TAG, "勿扰切换没生效（回读 filter=$current 请求=$target），开关保持原状态")
            }
        } catch (e: Exception) {
            Log.w(TAG, "勿扰切换失败: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 手电筒：走 CameraManager 的 torch 模式，不需要相机预览。 */
    private fun onToggleFlashlight(on: Boolean) {
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
                ?: return
            val id = cm.cameraIdList.firstOrNull { cid ->
                cm.getCameraCharacteristics(cid)
                    .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: run {
                Log.w(TAG, "这台设备没有带闪光灯的摄像头")
                return
            }
            cm.setTorchMode(id, on)
            _state.update { s -> s.copy(flashlightOn = on) }
        } catch (e: Exception) {
            Log.w(TAG, "手电切换失败: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 自动旋转：写 `ACCELEROMETER_ROTATION`。 */
    private fun onToggleAutoRotate(on: Boolean) {
        try {
            val ok = android.provider.Settings.System.putInt(
                contentResolver,
                android.provider.Settings.System.ACCELEROMETER_ROTATION,
                if (on) 1 else 0
            )
            if (ok) {
                _state.update { s -> s.copy(autoRotateOn = on) }
            } else {
                Log.w(TAG, "自动旋转开关没写进去（putInt=false），开关保持原状态")
            }
        } catch (e: Exception) {
            Log.w(TAG, "自动旋转切换失败: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 从系统读出真实状态，面板打开时对齐一次 —— 别让界面自己编一个初值。 */
    private fun syncSystemToggles() {
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            val max = am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
            val cur = am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
            val vol = if (max > 0) cur * 100 / max else _state.value.volume

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? android.app.NotificationManager
            val rotate = android.provider.Settings.System.getInt(
                contentResolver, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0
            ) == 1

            _state.update { s ->
                s.copy(
                    volume = vol,
                    wifiOn = wm?.isWifiEnabled ?: s.wifiOn,
                    dndOn = nm?.currentInterruptionFilter?.let {
                        it != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                    } ?: s.dndOn,
                    autoRotateOn = rotate,
                    brightness = currentBrightnessPercent()
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "读系统开关状态失败（保留现值）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 当前亮度百分比（0-100）。 */
    private fun currentBrightnessPercent(): Int {
        val override = window?.attributes?.screenBrightness ?: -1f
        if (override >= 0f) return (override * 100f).toInt().coerceIn(0, 100)

        val sys = try {
            android.provider.Settings.System.getInt(
                contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, -1
            )
        } catch (e: Exception) {
            Log.w(TAG, "读系统亮度失败（退回现值）: ${e.javaClass.simpleName} ${e.message}")
            -1
        }

        return if (sys in 0..255) (sys * 100 / 255).coerceIn(0, 100) else _state.value.brightness
    }

    // ── 布局偏好 ──

    /** 读回组件顺序。 */
    private fun loadLayoutPreference(): List<String> {
        val timePeriod = getCurrentTimePeriod()
        val prefs = getSharedPreferences("anzhi_dashboard_prefs", MODE_PRIVATE)
        val saved = prefs.getString("layout_order_$timePeriod", null)
        if (saved == null) return DEFAULT_WIDGET_ORDER

        val known = DEFAULT_WIDGET_ORDER.toSet()
        val parsed = saved.split(",")
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filter { id ->

                id in known
            }
            .distinct()

        if (parsed.isEmpty()) {
            Log.w(TAG, "布局偏好读出来是空的，回退默认顺序（period=$timePeriod raw=$saved）")
            return DEFAULT_WIDGET_ORDER
        }

        val missing = DEFAULT_WIDGET_ORDER.filter { it !in parsed }
        if (missing.isNotEmpty()) {
            Log.i(TAG, "布局偏好缺 ${missing.size} 个组件，补在末尾: $missing")
        }
        return parsed + missing
    }

    private fun getCurrentTimePeriod(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return when {
            hour in 6..11  -> "morning"
            hour in 12..17 -> "afternoon"
            hour in 18..23 -> "evening"
            else           -> "night"
        }
    }

    // ── 辅助 ──

    private fun openChat() {
        try {
            val intent = Intent().apply {
                setClassName(packageName,
                    "com.anzhi.os.chat.AnzhiChatActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "无法启动聊天: ${e.message}")
        }
    }
}
