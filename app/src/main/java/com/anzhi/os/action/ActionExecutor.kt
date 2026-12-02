package com.anzhi.os.action

import android.content.Context
import android.content.Intent
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import com.anzhi.os.ActionTransactionLock
import com.anzhi.os.AnzhiAccessibility
import com.anzhi.os.AnzhiManagerService
import android.anzhi.IAnzhiCoreService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 动作执行器 —— AnzhiAction → StepResult。 */
class ActionExecutor(
    private val context: Context,
    private val displayId: Int = 0,
    private val displaySize: Point? = null,
    private val onOpenAppSuccess: ((packageName: String) -> Unit)? = null,
    private val blacklistedPackages: Set<String> = emptySet(),

    private val onSpeak: ((text: String, voice: String, emotion: String) -> Unit)? = null,
    private val onQueryMemory: ((query: String, category: String, limit: Int) -> String)? = null,
    private val onLogMood: ((score: Int, label: String, note: String) -> Unit)? = null
) {
    // ── 核心后端 ──

    /** AnzhiCoreService AIDL 代理（优先路径）。 */
    private val coreService: IAnzhiCoreService?
        get() = AnzhiManagerService.coreProxy

    /** InputManager 隐藏 API 备用（需 platform_apis） */
    private val inputManager: InputManager by lazy {
        context.getSystemService(Context.INPUT_SERVICE) as InputManager
    }

    private val appLauncher = AppLauncher(context, displayId)

    /** 手机侧的那点本地存储：便签 / 心情 / 例程 / 记忆条目。 */
    private val localStore by lazy { AnzhiLocalStore.of(context) }




    @Volatile private var cachedSize: Point? = null

    private fun currentDisplaySize(): Point {
        val injected = displaySize
        if (injected != null) return injected   
        val live = try { realDisplaySize() } catch (_: Exception) { null }
        val cached = cachedSize
        if (live == null) {

            return cached ?: realDisplaySize()
        }
        if (cached == null || cached.x != live.x || cached.y != live.y) {
            if (cached != null) {
                Log.i(TAG, "显示尺寸变化 ${cached.x}x${cached.y} → ${live.x}x${live.y}" +
                    "（旋转/分屏）—— 此后 norm→px 按新尺寸换算")
            }
            cachedSize = live
        }
        return live
    }

    init {

        val injected = displaySize
        if (injected != null) {
            cachedSize = injected
        } else {
            val authoritative = realDisplaySize()
            val w = coreService?.displayWidth
            val h = coreService?.displayHeight
            if (w != null && w > 0 && h != null && h > 0 &&
                (w != authoritative.x || h != authoritative.y)
            ) {
                Log.w(
                    TAG,
                    "coreService 尺寸 ${w}x$h 与 DisplayManager 的 " +
                        "${authoritative.x}x${authoritative.y} 不一致 —— 用后者（与读树同源）"
                )
            }
            cachedSize = authoritative
        }
    }

    /** 本机真实显示尺寸。 */
    private fun realDisplaySize(): Point {
        if (displayId != Display.DEFAULT_DISPLAY) {
            Log.w(
                TAG,
                "displayId=$displayId 不是主屏，但读树侧（AnzhiAccessibility）固定用" +
                    " DEFAULT_DISPLAY —— 坐标会不同源，norm 换算会整屏偏移"
            )
        }
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(displayId) ?: dm.getDisplay(Display.DEFAULT_DISPLAY)
            ?: throw IllegalStateException("找不到显示设备 displayId=$displayId")
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) {
            throw IllegalStateException(
                "display ${display.displayId} 度量异常: ${metrics.widthPixels}x${metrics.heightPixels}"
            )
        }
        return Point(metrics.widthPixels, metrics.heightPixels)
    }

    private val swipeDirections = mapOf(
        "up" to intArrayOf(500, 700, 500, 300),
        "down" to intArrayOf(500, 300, 500, 700),
        "left" to intArrayOf(700, 500, 300, 500),
        "right" to intArrayOf(300, 500, 700, 500)
    )

    // ── 坐标转换 ──

    /** 归一化坐标轴 (0-1000) → 像素。 */
    private fun normToPx(n: Int, dimension: Int): Int {
        if (dimension <= 0) return 0

        val px = (n.coerceIn(0, 1000).toLong() * dimension / 1000).toInt()
        return px.coerceIn(0, dimension - 1)
    }

    /** 一次动作内只量一次屏幕（滑动的 4 个坐标不该量 4 遍） */
    private inline fun <T> withSize(block: (w: Int, h: Int) -> T): T {
        val s = currentDisplaySize()
        return block(s.x, s.y)
    }

    // ── 输入注入（隐藏 API，需 platform_apis） ──

    private fun buildMotionEvent(
        downTime: Long, eventTime: Long, action: Int, x: Float, y: Float
    ): MotionEvent {
        val pp = MotionEvent.PointerProperties().apply {
            id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val pc = MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y; pressure = 1.0f; size = 1.0f
        }
        return MotionEvent.obtain(downTime, eventTime, action, 1,
            arrayOf(pp), arrayOf(pc), 0, 0, 1.0f, 1.0f,
            0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    private fun injectEvent(event: MotionEvent): Boolean {
        return inputManager.injectInputEvent(event, INJECT_MODE_WAIT_FOR_FINISH)
    }

    /** 注入 + 回收。 */
    private fun injectAndRecycle(event: MotionEvent): Boolean {
        return try {
            injectEvent(event)
        } catch (e: Exception) {
            Log.e(TAG, "注入失败: ${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            recycleQuietly(event)
        }
    }


    private var gestureDownTime: Long? = null
    private var gestureX = 0f
    private var gestureY = 0f

    private fun markGestureDown(t: Long, x: Float, y: Float) {
        gestureDownTime = t; gestureX = x; gestureY = y
    }

    /** recycle 自己也会抛（already recycled）。 */
    private fun recycleQuietly(vararg events: MotionEvent?) {
        for (e in events) {
            try { e?.recycle() } catch (_: Exception) {}
        }
    }

    private fun markGestureUp() { gestureDownTime = null }

    private fun closeDanglingGesture() {
        val t = gestureDownTime ?: return
        gestureDownTime = null
        var cancel: MotionEvent? = null
        try {
            cancel = buildMotionEvent(
                t, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, gestureX, gestureY
            )
            inputManager.injectInputEvent(cancel, INJECT_MODE_ASYNC)
            Log.w(TAG, "手势中途退出，已补发 ACTION_CANCEL 收回悬空的手指（否则后续注入会被冻结）")
        } catch (e: Exception) {
            Log.e(TAG, "收回悬空手势失败，后续注入可能被冻结（需 shell 的 input motionevent UP 解）: ${e.message}")
        } finally {

            recycleQuietly(cancel)
        }
    }

    
    private fun injectTap(px: Int, py: Int): Boolean {
        val t = SystemClock.uptimeMillis()
        val down = buildMotionEvent(t, t, MotionEvent.ACTION_DOWN, px.toFloat(), py.toFloat())
        val up = buildMotionEvent(t, t + 50, MotionEvent.ACTION_UP, px.toFloat(), py.toFloat())

        val downOk = injectAndRecycle(down)
        if (!downOk) {
            recycleQuietly(up)
            return false
        }
        return injectAndRecycle(up)
    }

    
    private fun injectKeyPress(keyCode: Int): Boolean {
        val t = SystemClock.uptimeMillis()
        val down = KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        val up = KeyEvent(t, t + 50, KeyEvent.ACTION_UP, keyCode, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
        return inputManager.injectInputEvent(down, INJECT_MODE_WAIT_FOR_FINISH) &&
               inputManager.injectInputEvent(up, INJECT_MODE_WAIT_FOR_FINISH)
    }

    
    private suspend fun injectSwipe(px1: Int, py1: Int, px2: Int, py2: Int, durationMs: Long = 300): Boolean {
        val t = SystemClock.uptimeMillis()
        val down = buildMotionEvent(t, t, MotionEvent.ACTION_DOWN, px1.toFloat(), py1.toFloat())
        val downOk = injectAndRecycle(down)
        if (!downOk) return false
        markGestureDown(t, px1.toFloat(), py1.toFloat())


        return try {
            val frames = (durationMs / 16L).coerceAtLeast(1L)
            var moveOk = true
            for (i in 1..frames) {
                val fraction = i.toFloat() / frames
                val mx = px1 + (px2 - px1) * fraction
                val my = py1 + (py2 - py1) * fraction
                val move = buildMotionEvent(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, mx, my)

                val ok = try {
                    inputManager.injectInputEvent(move, INJECT_MODE_ASYNC)
                } catch (e: Exception) {
                    Log.e(TAG, "MOVE 注入失败: ${e.javaClass.simpleName} ${e.message}")
                    false
                } finally {
                    recycleQuietly(move)
                }
                if (!ok) moveOk = false
                delay(durationMs / frames)
            }
            val up = buildMotionEvent(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, px2.toFloat(), py2.toFloat())
            val upOk = injectAndRecycle(up)
            markGestureUp()
            downOk && moveOk && upOk
        } finally {
            closeDanglingGesture()
        }
    }

    /** 长按 (像素坐标)：与 injectSwipe 同护栏——delay 之后还要发 UP，中途取消会留下悬空的 DOWN。 */
    private suspend fun injectLongPress(px: Int, py: Int): Boolean {
        val t = SystemClock.uptimeMillis()
        val down = buildMotionEvent(t, t, MotionEvent.ACTION_DOWN, px.toFloat(), py.toFloat())
        val downOk = injectAndRecycle(down)
        if (!downOk) return false
        markGestureDown(t, px.toFloat(), py.toFloat())
        return try {
            delay(1000)
            val up = buildMotionEvent(t, t + 1000, MotionEvent.ACTION_UP, px.toFloat(), py.toFloat())
            val upOk = injectAndRecycle(up)
            markGestureUp()
            downOk && upOk
        } finally {
            closeDanglingGesture()
        }
    }

    /** 文字输入。 */
    private suspend fun injectTypeText(text: String): Boolean {
        if (text.isEmpty()) return false

        val direct = try {
            AnzhiAccessibility.instance?.setTextToFocusedInput(text) ?: false
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_SET_TEXT 路径异常: ${e.javaClass.simpleName} ${e.message}")
            false
        }
        if (direct) {
            Log.i(TAG, "文字输入走 ACTION_SET_TEXT（${text.length} 字）")
            return true
        }

        val hasNonAscii = text.any { it.code > 127 }
        Log.i(TAG, "ACTION_SET_TEXT 不可用，退到" + if (hasNonAscii) "剪贴板粘贴" else "按键序列")
        return if (hasNonAscii) typeViaClipboard(text) else typeViaKeyEvents(text)
    }

    private suspend fun typeViaKeyEvents(text: String): Boolean {
        val kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        val events = kcm.getEvents(text.toCharArray()) ?: return typeViaClipboard(text)
        var success = true
        for (event in events) {
            if (!inputManager.injectInputEvent(event, INJECT_MODE_WAIT_FOR_FINISH)) success = false
            delay(5)
        }
        return success
    }

    private suspend fun typeViaClipboard(text: String): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager

        val backup: android.content.ClipData? = try {
            cm.primaryClip
        } catch (_: Exception) {
            null
        }

        return withContext(NonCancellable) {
            try {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("text", text))
                val pressed = injectKeyPress(KeyEvent.KEYCODE_PASTE)

                delay(CLIPBOARD_RESTORE_DELAY_MS)
                pressed
            } finally {
                if (backup != null) {
                    try {
                        cm.setPrimaryClip(backup)
                    } catch (e: Exception) {
                        Log.w(TAG, "还原剪贴板失败: ${e.message}")
                    }
                }
            }
        }
    }

    private fun errorResponse(message: String): String = "错误: $message"

    companion object {
        private const val TAG = "ActionExecutor"
        private const val INJECT_MODE_ASYNC = 0
        private const val INJECT_MODE_WAIT_FOR_FINISH = 2
        /** 粘完到还原剪贴板之间的等待（毫秒）。 */
        private const val CLIPBOARD_RESTORE_DELAY_MS = 150L

        private val KEY_MAP = mapOf(
            "back" to KeyEvent.KEYCODE_BACK,
            "home" to KeyEvent.KEYCODE_HOME,
            "enter" to KeyEvent.KEYCODE_ENTER,
            "recent" to KeyEvent.KEYCODE_APP_SWITCH,
            "power" to KeyEvent.KEYCODE_POWER,
            "volume_up" to KeyEvent.KEYCODE_VOLUME_UP,
            "volume_down" to KeyEvent.KEYCODE_VOLUME_DOWN
        )
    }

    // ── 手势正门优先（P3） ──

    /** 手势正门是否可用。 */
    private fun gestureFrontDoor(): AnzhiAccessibility? {
        if (displayId != 0) return null
        val a11y = AnzhiAccessibility.instance ?: return null
        return if (a11y.canPerformGestures()) a11y else null
    }

    /** 点按走哪条路：**正门优先，失败逐次退回注入**。 */
    private suspend fun tapAt(px: Int, py: Int): Boolean {
        val a11y = gestureFrontDoor()
        if (a11y != null && a11y.gestureTap(px, py)) return true
        return injectTap(px, py)
    }

    private suspend fun swipeAt(px1: Int, py1: Int, px2: Int, py2: Int): Boolean {
        val a11y = gestureFrontDoor()
        if (a11y != null && a11y.gestureSwipe(px1, py1, px2, py2)) return true
        return injectSwipe(px1, py1, px2, py2)
    }

    private suspend fun longPressAt(px: Int, py: Int): Boolean {
        val a11y = gestureFrontDoor()
        if (a11y != null && a11y.gestureLongPress(px, py)) return true
        return injectLongPress(px, py)
    }

    // ── 核心：execute ──

    /** 执行一个动作，返回 StepResult。 */
    suspend fun execute(action: AnzhiAction, step: Int): StepResult {

        val startElapsed = android.os.SystemClock.elapsedRealtime()

        val (success, detail) = try {
            when (action) {
                is AnzhiAction.Tap -> withSize { w, h ->
                    val ok = tapAt(normToPx(action.x, w), normToPx(action.y, h))

                    ok to "点击 norm=(${action.x}, ${action.y})"
                }
                is AnzhiAction.LongPress -> withSize { w, h ->
                    val ok = longPressAt(normToPx(action.x, w), normToPx(action.y, h))
                    ok to "长按 norm=(${action.x}, ${action.y})"
                }
                is AnzhiAction.OpenApp -> {
                    val result = appLauncher.launch(action.appName)

                    if (result.packageName != null && result.packageName in blacklistedPackages) {
                        false to "无法打开受保护应用: ${action.appName}"
                    } else {

                        if (result.packageName != null) {
                            try {
                                onOpenAppSuccess?.invoke(result.packageName!!)
                            } catch (e: Exception) {
                                Log.w(TAG, "打开 App 的回调失败（已打开，忽略）: ${e.javaClass.simpleName} ${e.message}")
                            }
                        }
                        (result.packageName != null) to result.description
                    }
                }
                is AnzhiAction.Swipe -> {

                    val cx1 = action.x1
                    val cy1 = action.y1
                    val cx2 = action.x2
                    val cy2 = action.y2
                    if (cx1 != null && cy1 != null && cx2 != null && cy2 != null) {
                        val safe = clampSwipeToSafeArea(cx1, cy1, cx2, cy2)
                        if (safe == null) {

                            false to "滑动被拒：起点 $cx1,$cy1 与终点 $cx2,$cy2 " +
                                "之间没有有效位移（会被系统判成点击）"
                        } else {
                            val ok = withSize { w, h ->
                                swipeAt(
                                    normToPx(safe.x1, w), normToPx(safe.y1, h),
                                    normToPx(safe.x2, w), normToPx(safe.y2, h)
                                )
                            }
                            val note = if (safe.notes.isEmpty()) ""
                            else "（安全区夹紧：${safe.notes.joinToString("，")}）"

                            ok to "滑动 norm=(${safe.x1},${safe.y1})→(${safe.x2},${safe.y2})$note"
                        }
                    } else {

                        val coords = swipeDirections[action.direction.lowercase()]
                        if (coords == null) {
                            false to "未知滑动方向: ${action.direction}"
                        } else {

                            val safe = clampSwipeToSafeArea(coords[0], coords[1], coords[2], coords[3])
                            if (safe == null) {

                                false to "滑动的预置路径不合法（方向 ${action.direction}，" +
                                    "表里的值 ${coords.joinToString(",")} 没有有效位移）"
                            } else {
                                val ok = withSize { w, h ->
                                    swipeAt(
                                        normToPx(safe.x1, w), normToPx(safe.y1, h),
                                        normToPx(safe.x2, w), normToPx(safe.y2, h)
                                    )
                                }
                                ok to "滑动 ${action.direction} norm=(${safe.x1},${safe.y1})→(${safe.x2},${safe.y2})"
                            }
                        }
                    }
                }
                is AnzhiAction.KeyEvent -> {
                    val keyCode = KEY_MAP[action.key.lowercase()]
                    if (keyCode != null) {
                        val ok = injectKeyPress(keyCode)
                        ok to "按键: ${action.key}"
                    } else false to "未知按键: ${action.key}"
                }
                is AnzhiAction.TypeText -> {
                    val ok = injectTypeText(action.text)
                    // ==== 回执脱敏（R13）：这条 detail 会进审计库、也可能回给模型 ====
                    ok to "输入: ••••（${action.text.length} 字符）"
                }
                is AnzhiAction.Wait -> {
                    delay(action.durationMs)
                    true to "等待 ${AnzhiAction.Wait.describeDuration(action.durationMs)}"
                }
                is AnzhiAction.Finish -> true to "任务完成"
                is AnzhiAction.Fail -> false to "任务失败: ${action.reason}"

                is AnzhiAction.AskUser -> {
                    // 问她就走 speak：那条路上通知会弹、锁屏会亮、聊天界面点得进去，
                    // 她答完下一轮自然就回到对话里 —— 不用另造一个问答界面。
                    val q = action.question.trim()
                    if (q.isEmpty()) {
                        false to "ask_user 的 question 是空的，没问她"
                    } else if (onSpeak == null) {
                        false to "没有接上说话回调，ask_user 没有问出任何东西（${q.take(60)}）"
                    } else {
                        // 问句要用她自己的语气发出去，别加任何前缀 ——
                        // 通知栏里显示的就是这句话本身
                        onSpeak.invoke(q, "", "")
                        true to "问出去了（走 speak，通知栏会弹出）：${q.take(100)}"
                    }
                }
                is AnzhiAction.HandoffUser -> false to
                    "手机侧没有转交流程，handoff_user 没有把控制权交给任何人（${action.reason.take(60)}）" +
                    "⇒ 要交给她，直接用 speak 说清楚"
                is AnzhiAction.Note -> {
                    val id = localStore.addNote(action.note)
                    if (id > 0) true to "记下来了: ${action.note.take(100)}"
                    else false to "便签没写进去（内容为空或数据库失败）：${action.note.take(60)}"
                }

                is AnzhiAction.Remember -> {
                    val id = localStore.remember(action.key, action.value, action.category)
                    if (id > 0) {
                        true to "记住了: ${action.key} = ${action.value.take(80)}（存在本机，下次唤醒会递上去）"
                    } else {
                        false to "没存上（key 或 value 为空）：${action.key.take(60)}"
                    }
                }
                is AnzhiAction.ListApps -> {
                    val apps = appLauncher.listApps(action.keyword.ifBlank { null })
                    val kw = if (action.keyword.isNotBlank()) " 匹配 '${action.keyword}'" else ""
                    if (apps.isEmpty() && action.keyword.isNotBlank()) {
                        true to "未找到匹配 '${action.keyword}' 的应用，尝试换个关键词"
                    } else {
                        true to "已安装应用$kw (${apps.size}): ${apps.joinToString(", ")}"
                    }
                }
                is AnzhiAction.SaveRoutine -> {
                    val id = localStore.saveRoutine(
                        name = action.routineName,
                        icon = action.routineIcon,
                        instruction = action.routineInstruction,
                        scheduleType = action.scheduleType,
                        scheduleTime = action.scheduleTime,
                        scheduleRepeat = action.scheduleRepeat,
                        scheduleInterval = action.scheduleInterval,
                        scheduleLocation = action.scheduleLocation,
                    )
                    if (id > 0) true to "例程存下了: ${action.routineName}"
                    else false to "例程没存上（名字为空或数据库失败）：${action.routineName}"
                }
                // ── 安知专属 ──
                is AnzhiAction.Speak -> {

                    if (onSpeak == null) {
                        false to "没有接上说话回调，speak 没有播出任何声音（${action.text.take(50)}）"
                    } else {
                        onSpeak.invoke(action.text, action.voice, action.emotion)
                        true to "安知说: ${action.text.take(100)}"
                    }
                }
                is AnzhiAction.QueryMemory -> {
                    val result = onQueryMemory?.invoke(action.query, action.category, action.limit)
                    if (result == null) false to "没有接上记忆库查询回调，query_memory 什么都没查到" else true to result
                }
                is AnzhiAction.LogMood -> {
                    // 有回调就交给调用方（聊天页要即时刷新），没回调就落本机库 ——
                    // 服务端那条路上没有回调，以前就整个丢掉了
                    if (onLogMood != null) {
                        onLogMood.invoke(action.score, action.label, action.note)
                        localStore.logMood(action.score, action.label, action.note)
                        true to "记录心情: ${action.label} (${action.score}/10)"
                    } else {
                        val ok = localStore.logMood(action.score, action.label, action.note)
                        if (ok) true to "记录心情: ${action.label} (${action.score}/10)"
                        else false to "心情没记上: ${action.label}"
                    }
                }

                is AnzhiAction.Call -> placeCall(context, action.number)
                is AnzhiAction.SetAlarm -> setAlarm(context, action)
                is AnzhiAction.CreateNote -> createNote(context, action)
                is AnzhiAction.SendSms -> sendSms(context, action)
                is AnzhiAction.AddEvent -> addEvent(context, action)
                is AnzhiAction.Navigate -> navigate(context, action)
                is AnzhiAction.MediaControl -> mediaControl(context, action.command)
                is AnzhiAction.Torch -> setTorch(context, action.on)
                is AnzhiAction.SetVolume -> setVolume(context, action)
                is AnzhiAction.Clipboard -> clipboardCommand(context, action)
                is AnzhiAction.ShareOrOpen -> shareOrOpen(context, action)
                is AnzhiAction.FindContact -> findContact(context, action.query)
                is AnzhiAction.SetBrightness -> setBrightness(context, action.percent)
                is AnzhiAction.DeviceStatus -> deviceStatus(context, action.what)
                is AnzhiAction.ReadInfoBoard -> readInfoBoard(context, action.kind)
                is AnzhiAction.WhereAmI -> whereAmI(context)
                is AnzhiAction.RecentNotifications -> recentNotifications(action.limit)
                is AnzhiAction.AppInfo -> appInfo(action.query)
                is AnzhiAction.OpenAppSettings -> openAppSettings(action.packageName)
                is AnzhiAction.TakePhoto -> takePhoto(action)
                is AnzhiAction.LookGallery -> lookGallery(action)
                is AnzhiAction.BodyRead -> bodyRead(action.what)
                is AnzhiAction.LookTrack -> lookTrack(action.limit)

                // 直达界面 / 开 PWA 的实现都只在 AnzhiManagerService 里有一份
                //（带参数校验和审计），这里转过去，不另写一遍。
                is AnzhiAction.OpenTarget ->
                    AnzhiManagerService.sharedOpenTarget(action.target, action.path)

                is AnzhiAction.OpenPwa ->
                    AnzhiManagerService.sharedOpenPwa(action.page)

                is AnzhiAction.Vibrate -> {
                    val v = context.getSystemService(Context.VIBRATOR_SERVICE)
                        as? android.os.Vibrator
                    if (v == null || !v.hasVibrator()) {
                        false to "这台机器没有震动马达"
                    } else {
                        v.vibrate(action.durationMs)
                        true to "震了 ${action.durationMs}ms"
                    }
                }

                is AnzhiAction.SignPhoto -> {
                    val f = java.io.File(action.path)
                    if (!f.isFile) {
                        false to "没有这张照片: ${action.path}"
                    } else {
                        val clean = com.anzhi.os.photo.AnzhiPhotoSigner
                            .sanitizeComment(action.comment)
                        if (clean == null) {
                            // 空的 / 纯标点 / 超过 24 字 —— 不签，也不拿模板凑
                            false to "这句话不能签（空的、只有标点、或超过 " +
                                "${com.anzhi.os.photo.AnzhiPhotoSigner.MAX_COMMENT_CHARS} 字）"
                        } else {
                            val url = com.anzhi.os.photo.AnzhiPhotoSigner
                                .signViaVps(context, f, clean, action.withSignature)
                            if (url != null) true to "签好了，在相册里: $url"
                            else false to "没签上（网关没配或排字失败）"
                        }
                    }
                }

                // 抓界面内容那个实现只在 AnzhiManagerService 里有一份（带逐个失败原因），
                // 这里转过去，不另写一遍。
                is AnzhiAction.CaptureScreen -> AnzhiManagerService.sharedCaptureScreen()

                is AnzhiAction.Listen -> runListen(context, action)
            }
        } catch (e: CancellationException) {

            throw e
        } catch (e: Exception) {

            false to "执行异常: ${briefErr(e)}"
        }

        val duration = android.os.SystemClock.elapsedRealtime() - startElapsed
        return StepResult(
            step = step, actionType = action.typeName, thought = action.thought,
            success = success, detail = detail, durationMs = duration, completed = false
        )
    }

    // ── 通知与位置 ──

    /**
     * 查最近的通知。
     *
     * 用 `NotificationListenerService.getActiveNotifications()` —— 只拿**当前还在通知栏上的**，
     * 拿不到已经被划掉的。这是系统限制，不是没实现：被划掉的通知要靠自己的监听服务存下来。
     */
    private fun recentNotifications(limit: Int): Pair<Boolean, String> {
        val listener = com.anzhi.os.AnzhiNotificationAssistant.instance
            ?: return false to "通知没读到：通知监听服务没在跑（可能被系统关了或者还没授通知使用权）"

        return try {
            val active = listener.activeNotifications ?: emptyArray()
            if (active.isEmpty()) {
                return true to "通知栏现在是空的"
            }
            val lines = active
                .filter { it.packageName != context.packageName }
                .take(limit)
                .map { sbn ->
                    val n = sbn.notification
                    val title = n.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)
                        ?.toString()?.trim().orEmpty()
                    val text = n.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT)
                        ?.toString()?.trim().orEmpty()
                    val who = title.ifBlank { sbn.packageName }
                    val body = text.take(80)
                    "· $who${if (body.isBlank()) "" else "：$body"}"
                }
            if (lines.isEmpty()) return true to "通知栏里只有安知自己的，没有别的"
            true to "通知栏 ${lines.size} 条：\n" + lines.joinToString("\n")
        } catch (e: Exception) {
            Log.w(TAG, "读通知失败: ${briefErr(e)}")
            false to "通知没读到：${briefErr(e)}"
        }
    }

    /** 查已装应用的详情 —— `list_apps` 只给名字，这个给包名和版本。 */
    private fun appInfo(query: String): Pair<Boolean, String> {
        if (query.isBlank()) return false to "查应用没成：query 为空"

        val pm = context.packageManager
        val all = try {
            pm.getInstalledPackages(0)
        } catch (e: Exception) {
            return false to "查应用没成：${briefErr(e)}"
        }

        val q = query.lowercase()
        val hit = all.filter { pi ->
            val label = try {
                pi.applicationInfo?.let { pm.getApplicationLabel(it).toString() } ?: ""
            } catch (_: Exception) {
                ""
            }
            pi.packageName.lowercase().contains(q) || label.lowercase().contains(q)
        }

        if (hit.isEmpty()) return true to "没找到名字或包名含「$query」的应用"

        val lines = hit.take(8).map { pi ->
            val label = try {
                pi.applicationInfo?.let { pm.getApplicationLabel(it).toString() } ?: pi.packageName
            } catch (_: Exception) {
                pi.packageName
            }
            val ver = pi.versionName ?: "?"
            "· $label  ${pi.packageName}  v$ver"
        }
        return true to "找到 ${hit.size} 个：\n" + lines.joinToString("\n")
    }

    /** 打开应用设置页 —— 清缓存、改权限这类排障常用。 */
    private fun openAppSettings(pkg: String): Pair<Boolean, String> {
        if (pkg.isBlank()) return false to "打开设置没成：包名为空"

        // 先确认这个包真的装着，否则打开的是一个空白页
        val exists = try {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        } catch (_: Exception) {
            false
        }
        if (!exists) return false to "打开设置没成：没有装 $pkg"

        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.fromParts("package", pkg, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchSystem(context, intent, "应用设置") { "已打开 $pkg 的设置页" }
    }

    /**
     * 自己按一次快门。
     *
     * 落在安知自己的目录下（`files/photos/`），**不进相册** ——
     * 要不要给别人看见由她决定（签名那条链会送去 `gallery_store`）。
     * 回执带路径：她下一句可能就用这个路径去签名。
     */
    private suspend fun takePhoto(action: AnzhiAction.TakePhoto): Pair<Boolean, String> {
        val facing = when (action.lens) {
            "front", "前置", "selfie" ->
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            "back", "后置", "rear", "" ->
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
            else -> return false to "拍照没成：不认识 '${action.lens}'（要 back / front）"
        }

        if (!com.anzhi.os.photo.AnzhiCamera.hasCamera(context, facing)) {
            val which = if (facing ==
                android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT) "前置" else "后置"
            return false to "拍照没成：这台机器没有${which}相机"
        }

        val dir = java.io.File(context.filesDir, "photos").apply { if (!exists()) mkdirs() }
        val file = java.io.File(dir, "anzhi_${System.currentTimeMillis()}.jpg")
        // capture() 里有 await()，最长阻塞 6 秒 —— 不能在主线程上等
        val shot = withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.anzhi.os.photo.AnzhiCamera.capture(context, file, facing)
        }
        if (shot == null) {
            if (file.exists() && file.length() == 0L) file.delete()
            return false to "拍照没成：相机读不到图（可能被别的 App 占着，或者刚开机还没准备好）"
        }
        if (shot.length() <= 0L) return false to "拍照没成：图是空的（0 字节）"

        Log.i(TAG, "拍照成功: ${shot.name} ${shot.length()} 字节")
        return true to "拍好了：${shot.absolutePath}（${shot.length() / 1024} KB）"
    }

    /**
     * 看相册。只读 —— 要签名的图走 `sign_photo`，这条只负责「看得见」。
     */
    private suspend fun lookGallery(action: AnzhiAction.LookGallery): Pair<Boolean, String> {
        val items = withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (action.query.isBlank()) {
                com.anzhi.os.photo.AnzhiGallery.recent(context, action.limit)
            } else {
                com.anzhi.os.photo.AnzhiGallery.search(context, action.query, action.limit)
            }
        }

        // 查挂了 ≠ 相册是空的。混成一句话她会以为自己手机里真没照片。
        if (com.anzhi.os.photo.AnzhiGallery.lastQueryFailed) {
            return false to "看不了相册：系统不让查（多半是没给读相册的权限）"
        }

        if (items.length() == 0) {
            return true to if (action.query.isBlank()) {
                "相册里一张照片都没有"
            } else {
                "相册里没有名字/相册名带「${action.query}」的照片"
            }
        }

        val lines = (0 until items.length()).map { i ->
            val o = items.getJSONObject(i)
            val album = o.optString("album")
            val size = if (o.optInt("width") > 0) " ${o.optInt("width")}×${o.optInt("height")}" else ""
            "· ${o.optString("name").ifBlank { "未命名" }}$size" +
                (if (album.isBlank()) "" else "（$album）") +
                " · ${describeAgo(o.optLong("added_at", 0))}"
        }
        val head = if (action.query.isBlank()) "最近的 ${items.length()} 张" else "找到 ${items.length()} 张"
        return true to "$head：\n" + lines.joinToString("\n")
    }

    /** 身体读数：计步 / 能感觉到哪些东西。 */
    private suspend fun bodyRead(what: String): Pair<Boolean, String> {
        // 读传感器要等回调（最长 1.5 秒），不能在主线程上等
        return when (what) {
            "steps", "步数" -> {
                val o = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.anzhi.os.hardware.AnzhiBodyProbe.stepsToday(context)
                }
                if (!o.optBoolean("available", false)) {
                    false to o.optString("reason").ifBlank { "步数读不到" }
                } else {
                    val note = o.optString("note")
                    true to "今天走了 ${o.optLong("steps", 0)} 步" +
                        (if (note.isBlank()) "" else "（$note）")
                }
            }
            "proximity", "距离" -> {
                val o = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.anzhi.os.hardware.AnzhiBodyProbe.proximity(context)
                }
                if (!o.optBoolean("available", false)) {
                    false to o.optString("reason").ifBlank { "距离传感器读不到" }
                } else {
                    true to if (o.optBoolean("near", false)) {
                        "手机贴着东西（多半在兜里/包上）"
                    } else {
                        "手机露着"
                    }
                }
            }
            else -> {
                val caps = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.anzhi.os.hardware.AnzhiBodyProbe.capabilities(context)
                }
                if (!caps.optBoolean("available", false)) {
                    return false to caps.optString("reason").ifBlank { "传感器清单读不到" }
                }
                val f = caps.optJSONObject("features") ?: org.json.JSONObject()
                fun mark(k: String) = if (f.optBoolean(k, false)) "有" else "没有"
                val lines = listOf(
                    "计步：${mark("step_counter")}",
                    "走动检测：${mark("step_detector")}",
                    "大动作：${mark("significant_motion")}",
                    "距离（贴脸/口袋）：${mark("proximity")}",
                    "光线：${mark("light")}",
                    "心率：${mark("heart_rate")}",
                    "气压：${mark("pressure")}",
                    "环境温度：${mark("ambient_temperature")}",
                    "湿度：${mark("relative_humidity")}",
                    "体温：${mark("body_temperature")}",
                )
                true to "这台机器一共 ${caps.optInt("count", 0)} 个传感器：\n" +
                    lines.joinToString("\n")
            }
        }
    }

    /**
     * 走过的地方。
     *
     * 点来自本机库（`AnzhiLocationProbe` 一百米落一个）。
     * **只回文字摘要**：一串经纬度对她说没意义。要画图的走 `/box/map/`。
     */
    private suspend fun lookTrack(limit: Int): Pair<Boolean, String> {
        val pts = withContext(kotlinx.coroutines.Dispatchers.IO) {
            localStore.recentTrackPoints(limit)
        }
        if (pts.length() == 0) {
            return true to "还没有轨迹点（可能定位没开、或者刚起来还没走动）"
        }

        // 查询是 DESC（新的在前），算里程要按时间正序
        val ordered = (pts.length() - 1 downTo 0).map { pts.getJSONObject(it) }

        var meters = 0.0
        for (i in 1 until ordered.size) {
            val a = ordered[i - 1]
            val b = ordered[i]
            val res = FloatArray(1)
            android.location.Location.distanceBetween(
                a.optDouble("lat"), a.optDouble("lng"),
                b.optDouble("lat"), b.optDouble("lng"), res
            )
            meters += res[0]
        }

        val firstT = ordered.first().optLong("t", 0)
        val lastT = ordered.last().optLong("t", 0)
        val minutes = if (lastT > firstT) (lastT - firstT) / 60 else 0
        return true to "最近 ${ordered.size} 个点（一百米一个）：路上累计 " +
            "${"%.1f".format(meters / 1000.0)} 公里，跨 $minutes 分钟"
    }

    /** 时间戳 → 「几分钟前」这种说法。 */
    private fun describeAgo(ms: Long): String {
        if (ms <= 0) return "时间不明"
        val s = (System.currentTimeMillis() - ms) / 1000
        return when {
            s < 60 -> "刚刚"
            s < 3600 -> "${s / 60} 分钟前"
            s < 86400 -> "${s / 3600} 小时前"
            else -> "${s / 86400} 天前"
        }
    }

    /** 异常 → `类型: 消息`；NPE 的 message 是 null，只打 message 等于没说。 */
    private fun briefErr(e: Throwable): String {        val t = e.javaClass.simpleName.ifBlank { "throwable" }
        val m = e.message?.takeIf { it.isNotBlank() } ?: return t
        return "$t: $m"
    }

    // ── 批量执行（ActionTransactionLock 集成） ──

    /** 通过全局事务锁批量执行动作序列。 */
    suspend fun executeBatch(
        actions: List<AnzhiAction>,
        description: String = "批量操作",
        canCancelPrevious: Boolean = true
    ): List<StepResult> {
        if (actions.isEmpty()) return emptyList()

        val deferred = CompletableDeferred<List<StepResult>>()
        val results = mutableListOf<StepResult>()

        ActionTransactionLock.submit(ActionTransactionLock.ActionTask(
            canCancelPrevious = canCancelPrevious,
            description = description,
            action = {
                for ((i, action) in actions.withIndex()) {
                    try {
                        val result = execute(action, step = i + 1)
                        results.add(result)
                        if (!result.success) {
                            Log.w(TAG, "步骤 ${i + 1}/${actions.size} 失败: ${result.detail}，终止后续步骤")
                            break
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        val reason = ActionTransactionLock.consumeCancelReason()
                        Log.i(TAG, "批量操作被取消: $description " +
                            "(原因=$reason，已完成 ${results.size}/${actions.size} 步)")
                        if (results.isEmpty()) {
                            results.add(cancelledStep(action, reason, actions.size))
                        }
                        deferred.complete(results.toList())
                        throw e
                    }
                }
                deferred.complete(results.toList())
            },

            onDiscarded = { discardReason ->
                Log.w(TAG, "批量任务被丢弃，未执行任何一步: $description (原因=$discardReason)")
                if (actions.isNotEmpty()) {
                    results.add(noStepRun(actions.first(), discardReason))
                }
                deferred.complete(results.toList())
            }
        ))

        return deferred.await()
    }

    /**
     * 被取消时给模型的那一条回执。
     *
     * 四种原因分开说 —— 「被你的新指令挤掉了」和「超时了」对上游是完全不同的两件事：
     * 前者重发就行，后者说明这个动作本身卡住了，重发还是会卡。
     */
    private fun cancelledStep(
        action: AnzhiAction,
        reason: ActionTransactionLock.CancelReason?,
        totalSteps: Int
    ): StepResult {
        val detail = when (reason) {
            ActionTransactionLock.CancelReason.PREEMPTED ->
                "这一步没做完：被新指令打断了（你在这之前又发了一条）。" +
                    "手机上停在中间状态，没做的部分需要重新发一次。"
            ActionTransactionLock.CancelReason.TIMEOUT ->
                "这一步没做完：单个动作超过 120 秒，已被强制中止。" +
                    "重发大概率还是会卡在同一个地方，先想想是不是界面没到位。"
            ActionTransactionLock.CancelReason.ERROR ->
                "这一步没做完：执行时出了异常，已中止。" +
                    "重发之前先读一次树，看看界面是不是跟预期不一样。"
            ActionTransactionLock.CancelReason.MANUAL ->
                "这一步没做完：被主动叫停了（紧急停止之类）。" +
                    "手机上一个动作都没继续做。"
            null ->
                "这一步没做完：被取消，但没记下具体原因（可能是上一次取消留下的信号）。" +
                    "重发一次；要是反复这样，说明取消原因的传递断了。"
        }
        return StepResult(
            step = 1, actionType = action.typeName, thought = action.thought,
            success = false,
            detail = if (totalSteps > 1) "$detail（这一批共 $totalSteps 步）" else detail,
            durationMs = 0, completed = false
        )
    }

    /**
     * 一步都没跑就被丢弃时给模型的那一条回执。
     *
     * 关键区别：`QUEUE_CLOSED` 不是 Cami 的意思（服务在停），重发就行；
     * `EMERGENCY_STOP` 是她主动掐的，重发前先确认她还要不要；
     * `PREEMPTED` 是被她自己后面的指令顶掉的，说明她换主意了。
     * 原来这四种一律返回空列表 ⇒ 上游拿到的是"任务在开始前就被丢弃"一句糊话。
     */
    private fun noStepRun(
        action: AnzhiAction,
        reason: ActionTransactionLock.DiscardReason
    ): StepResult {
        val detail = when (reason) {
            ActionTransactionLock.DiscardReason.QUEUE_CLOSED ->
                "这一步没执行：服务正在停止，队列已关。不是你操作的问题，重发一次就行。"
            ActionTransactionLock.DiscardReason.PREEMPTED ->
                "这一步没执行：被后来的指令挤掉了（手机上有更新的请求排在前面）。" +
                    "如果还需要这一步，重新发。"
            ActionTransactionLock.DiscardReason.EMERGENCY_STOP ->
                "这一步没执行：紧急停止生效中，手机上一个动作都没做。" +
                    "要恢复得先解除紧急停止，否则重发也会被丢弃。"
            ActionTransactionLock.DiscardReason.EMPTY_ACTION ->
                "这一步没执行：动作本身是空的（调用方没填内容），手机上什么都没做。"
        }
        return StepResult(
            step = 1, actionType = action.typeName, thought = action.thought,
            success = false,
            detail = detail,
            durationMs = 0, completed = false
        )
    }

    /** 通过全局事务锁执行单个动作。 */
    suspend fun executeLocked(
        action: AnzhiAction,
        description: String = action.typeName,
        canCancelPrevious: Boolean = true
    ): StepResult {
        val results = executeBatch(listOf(action), description, canCancelPrevious)
        results.firstOrNull()?.let { return it }

        // 走到这儿说明 executeBatch 连一条回执都没给 —— 正常路径不会这样
        // （取消有 cancelledStep、丢弃有 noStepRun，两条都补了回执）。
        // 留着是安全网：宁可说"没执行"，也不许把取消静默成成功。
        return StepResult(
            step = 0, actionType = action.typeName, thought = action.thought,
            success = false,
            detail = "这一条没有执行：执行器没有返回任何结果（既没跑、也没给原因）。" +
                "手机上一个动作都没做；重发一次，要是反复这样就是执行器的回执逻辑断了。",
            durationMs = 0, completed = false
        )
    }
}
