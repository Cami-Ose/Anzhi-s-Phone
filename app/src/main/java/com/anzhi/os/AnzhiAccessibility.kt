package com.anzhi.os

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/** 安知的眼睛——静默读 UI 树。 */
class AnzhiAccessibility : AccessibilityService() {

    companion object {
        private const val TAG = "AnzhiAccessibility"

        // ── 安全上限（防 OOM / ANR） ──
        private const val MAX_DEPTH = 20          
        private const val MAX_NODES = 200         
        private const val NODE_TIMEOUT_MS = 500L  

        /** 密码框的替身：框里打了什么都不许出这台手机（R13）。 */
        private const val MASKED_TEXT = "••••"


        @Volatile
        var instance: AnzhiAccessibility? = null
            private set

        /** 服务死亡回调 */
        var onServiceDied: (() -> Unit)? = null



        
        fun annotateLines(lines: List<String>): List<String> {
            val n = lines.size
            if (n == 0) return lines

            val keys = ArrayList<String>(n)
            val classes = ArrayList<String>(n)
            for (line in lines) {
                val cls = extractFieldPure(line, "class").orEmpty()
                classes.add(cls)

                val idPart = extractFieldPure(line, "id").orEmpty()
                val label = extractFieldPure(line, "text")?.takeIf { it.isNotBlank() }
                    ?: extractFieldPure(line, "hint")?.takeIf { it.isNotBlank() }
                    ?: extractFieldPure(line, "desc")?.takeIf { it.isNotBlank() }

                keys.add(
                    when {
                        label != null -> "$label|$idPart"
                        idPart.isNotBlank() -> "$cls/$idPart"
                        else -> ""      
                    }
                )
            }

            val keyTotal = HashMap<String, Int>()
            for (k in keys) keyTotal[k] = (keyTotal[k] ?: 0) + 1

            val runLength = IntArray(n)
            var i = 0
            while (i < n) {
                var j = i
                while (j + 1 < n && classes[j + 1] == classes[i]) j++
                val len = j - i + 1
                for (k in i..j) runLength[k] = len
                i = j + 1
            }

            val out = ArrayList<String>(n)
            val keySeen = HashMap<String, Int>()
            var runSeen = 0
            for (idx in 0 until n) {
                var line = lines[idx]
                val seen = (keySeen[keys[idx]] ?: 0) + 1
                keySeen[keys[idx]] = seen
                val total = keyTotal[keys[idx]] ?: 1


                if (idx == 0 || classes[idx] != classes[idx - 1]) runSeen = 0
                runSeen++
                if (runLength[idx] >= 3) line += " idx=$runSeen/${runLength[idx]}"


                if (keys[idx].isNotEmpty() && total > 1) line += " dup=$seen/$total"

                out.add(line)
            }
            return out
        }

        /** 从一行里取字段值；没命中返回 null（区别于"命中但为空"的 ""）。 */
        fun extractFieldPure(line: String, name: String): String? {

            val quoted = Regex("""\b${Regex.escape(name)}='((?:[^'\\]|\\.)*)'""")
            quoted.find(line)?.let { return unescapeFromTree(it.groupValues[1]) }
            val bare = Regex("""\b${Regex.escape(name)}=([^\s']+)""")
            return bare.find(line)?.groupValues?.getOrNull(1)
        }

        /** `escapeForTree` 的逆操作 —— 把写侧转义过的串还原成原文。 */
        fun unescapeFromTree(s: String): String {
            if (s.indexOf('\\') < 0) return s
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> { sb.append('\\'); i += 2 }
                        '\'' -> { sb.append('\''); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }

                        else -> { sb.append(c); i += 1 }
                    }
                } else {
                    sb.append(c)
                    i += 1
                }
            }
            return sb.toString()
        }

        /** 像素轴 → 0-1000 归一化从两处重复的公式里抽出来的唯一口径）。 */
        fun normalizeAxis(px: Int, axisPx: Int): Int =
            if (axisPx <= 0) 0 else (px.toLong() * 1000 / axisPx).toInt().coerceIn(0, 1000)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val isAlive = AtomicBoolean(false)


    @Volatile private var cachedDisplaySize: Point? = null

    private val displaySize: Point
        get() {
            val live = readRealDisplaySize()
            val cached = cachedDisplaySize
            if (cached != null && live != null &&
                cached.x == live.x && cached.y == live.y
            ) return cached
            if (live != null) {
                if (cached != null) {
                    Log.i(TAG, "显示尺寸变化 ${cached.x}x${cached.y} → ${live.x}x${live.y}" +
                        "（旋转/分屏）—— 此后 norm 按新尺寸算")
                }
                cachedDisplaySize = live
                return live
            }

            return cached ?: legacyDisplaySize()
        }

    /** 实时量一次；取不到返回 null（不抛——读树不该因为量屏幕失败整个挂掉） */
    private fun readRealDisplaySize(): Point? = try {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        if (display != null) display.getRealMetrics(metrics)
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            Point(metrics.widthPixels, metrics.heightPixels)
        } else null
    } catch (_: Exception) {
        null
    }

    private fun legacyDisplaySize(): Point {

        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val size = Point()
            wm.defaultDisplay.getRealSize(size)
            Log.w(TAG, "displaySize 退回 WindowManager 口径（${size.x}x${size.y}）——" +
                "可能与 ActionExecutor 不同源，坐标需要真机核对")
            size
        } catch (e: Exception) {

            Log.e(TAG, "displaySize 两条路都量不到（${e.javaClass.simpleName}），" +
                "退回 1080x2400 占位；本次换算的 norm 坐标不可信")
            Point(1080, 2400)
        }
    }

    // ── 生命周期 ──

    override fun onCreate() {
        super.onCreate()
        instance = this
        isAlive.set(true)

        Log.i(TAG, "👁️ 安知之眼已开启")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        try {

            val info = AccessibilityServiceInfo().apply {
                eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                        AccessibilityEvent.TYPE_VIEW_CLICKED or
                        AccessibilityEvent.TYPE_VIEW_FOCUSED or
                        AccessibilityEvent.TYPE_VIEW_SCROLLED
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                        AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                        AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                notificationTimeout = 100 
            }
            setServiceInfo(info)
            Log.i(TAG, "👁️ 安知之眼服务已连接，配置已应用")
        } catch (e: Exception) {
            Log.e(TAG, "无障碍配置没应用上（会收不到窗口事件）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {

        try {
            when (event?.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    Log.d(TAG, "窗口切换: ${event?.packageName} → ${event?.className}")

                    AnzhiManagerService.feedForegroundApp(event?.packageName?.toString())
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {

                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "窗口事件处理失败（继续听下一个）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 系统要求中断当前反馈（用户按了 Home 之类）。 */
    override fun onInterrupt() {
        Log.w(TAG, "安知之眼被要求中断当前反馈（服务仍在线）")
    }

    override fun onDestroy() {
        isAlive.set(false)
        instance = null

        try {
            onServiceDied?.invoke()
        } catch (e: Exception) {
            Log.w(TAG, "死亡遗嘱回调失败（继续销毁）: ${e.javaClass.simpleName} ${e.message}")
        }
        Log.i(TAG, "安知之眼已关闭（死亡遗嘱已发送）")
        super.onDestroy()
    }

    // ── isAlive ──

    fun isServiceAlive(): Boolean = isAlive.get()

    // ── 手势正门：dispatchGesture（P3） ──

    /** 审计：这个服务以前一笔都不记，手势是它唯一会改变屏幕的动作，先记这条。 */
    private val auditLog by lazy { AnzhiAuditLog(this) }

    /** 能力位：`CAN_PERFORM_GESTURES`（0x20）。 */
    fun canPerformGestures(): Boolean =
        ((serviceInfo?.capabilities ?: 0) and
            AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES) != 0

    /** 点按 (像素坐标)：走 `dispatchGesture`，**不走 injectInputEvent**。 */
    suspend fun gestureTap(px: Int, py: Int, timeoutMs: Long = 2000L): Boolean {
        val path = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
        return dispatchPath("tap", path, 40L, timeoutMs, "($px, $py)")
    }

    /** 滑动：从 (x1,y1) 直线到 (x2,y2)。 */
    suspend fun gestureSwipe(
        x1: Int, y1: Int, x2: Int, y2: Int,
        durationMs: Long = 300L, timeoutMs: Long = 3000L
    ): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatchPath("swipe", path, durationMs, timeoutMs, "($x1,$y1)->($x2,$y2)")
    }

    /** 长按：同一个点停住不放。 */
    suspend fun gestureLongPress(px: Int, py: Int, durationMs: Long = 1000L, timeoutMs: Long = 3000L): Boolean {
        val path = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
        return dispatchPath("long_press", path, durationMs, timeoutMs, "($px, $py)")
    }

    /** 真正下发。 */
    private suspend fun dispatchPath(
        kind: String, path: Path, durationMs: Long, timeoutMs: Long, detail: String
    ): Boolean {
        if (!canPerformGestures()) {
            Log.w(TAG, "手势正门不可用：capabilities=${serviceInfo?.capabilities} 缺 CAN_PERFORM_GESTURES")
            audit("gesture_skipped", "$kind $detail", "no_capability")
            return false
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L)))
            .build()
        val outcome: Boolean? = try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    val accepted = dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(g: GestureDescription?) {
                            if (cont.isActive) cont.resume(true)
                        }

                        override fun onCancelled(g: GestureDescription?) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }, handler)

                    if (!accepted && cont.isActive) cont.resume(false)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {

            throw e
        } catch (e: Exception) {
            Log.e(TAG, "手势正门异常：${e.message}")
            null
        }
        val result = when (outcome) {
            true -> "completed"
            false -> "cancelled"
            null -> "timeout_or_error"
        }
        audit("gesture_$kind", detail, result)

        if (outcome == true) {
            Log.i(TAG, "手势正门走完（completed）：$kind $detail")
        } else {
            Log.w(TAG, "手势正门未走完（$result）：$kind $detail")
        }
        return outcome == true
    }

    private fun audit(actionType: String, payload: String, result: String) {
        try {
            auditLog.log(actionType, payload, result)
        } catch (e: Exception) {
            Log.w(TAG, "审计写入失败（不影响手势本身）：${e.message}")
        }
    }

    // ── 核心：读 UI 树，序列化为 JSON ──

    /** 截断原因（`truncated_by` 的唯一口径）。 */
    private fun truncatedReason(
        nodeCount: Int,
        timedOut: Boolean,
        depthCut: Boolean,
    ): String = when {
        timedOut -> "timeout"
        depthCut -> "depth"
        nodeCount >= MAX_NODES -> "count"
        else -> ""
    }

    /** 获取紧凑版 UI 树——去掉冗余字段，适合塞进 LLM 上下文。 */
    fun getUITreeCompact(): JSONObject {
        val startElapsed = android.os.SystemClock.elapsedRealtime()
        val root = getRootSafely() ?: return JSONObject().apply {
            put("error", "no_root")
        }

        val result = JSONObject()
        result.put("app", root.packageName?.toString() ?: "unknown")

        val nodeCount = AtomicInteger(0)
        val timedOut = AtomicBoolean(false)
        val depthCut = AtomicBoolean(false)
        val strings = JSONArray()

        try {
            serializeNodeCompact(root, depth = 0, nodeCount = nodeCount, timedOut = timedOut,
                depthCut = depthCut,
                deadlineMs = startElapsed + NODE_TIMEOUT_MS, target = strings)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }


        val annotated = annotateDuplicatesAndIndexes(strings)

        result.put("node_count", nodeCount.get())
        result.put("truncated", nodeCount.get() >= MAX_NODES || timedOut.get() || depthCut.get())
        result.put("truncated_by", truncatedReason(nodeCount.get(), timedOut.get(), depthCut.get()))
        result.put("nodes", annotated)
        result.put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - startElapsed)
        return result
    }

    /** 给同名节点加序号、给连续同类节点加位置序号（P0-2 / P0-3）。 */
    private fun annotateDuplicatesAndIndexes(nodes: JSONArray): JSONArray {
        val n = nodes.length()
        if (n == 0) return nodes
        val lines = ArrayList<String>(n)
        for (i in 0 until n) lines.add(nodes.optString(i))
        val out = JSONArray()

        for (line in annotateLines(lines)) out.put(line)
        return out
    }

    // ── 序列化（紧凑模式） ──

    private fun serializeNodeCompact(
        node: AccessibilityNodeInfo,
        depth: Int,
        nodeCount: AtomicInteger,
        timedOut: AtomicBoolean,
        depthCut: AtomicBoolean,
        deadlineMs: Long,
        target: JSONArray
    ) {

        if (depth > MAX_DEPTH) {
            depthCut.set(true)
            return
        }
        if (nodeCount.get() >= MAX_NODES) return
        if (android.os.SystemClock.elapsedRealtime() > deadlineMs) {
            timedOut.set(true)
            return
        }

        if (isInterestingNode(node)) {
            nodeCount.incrementAndGet()
            target.put(serializeOneNodeCompact(node))
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (nodeCount.get() >= MAX_NODES) break

            if (android.os.SystemClock.elapsedRealtime() > deadlineMs) {
                timedOut.set(true)
                break
            }

            var child: AccessibilityNodeInfo? = null
            try {
                child = node.getChild(i)
                if (child != null) {
                    serializeNodeCompact(child, depth + 1, nodeCount, timedOut, depthCut, deadlineMs, target)
                }
            } catch (e: Exception) {
                Log.d(TAG, "getChild($i) 失败(compact): ${e.message}")
            } finally {
                try { child?.recycle() } catch (_: Exception) {}
            }
        }
    }

    /** 按**字符（码点）**截断，绝不在代理对中间切一刀。 */
    private fun takeChars(s: String?, maxChars: Int): String {
        if (s == null || s.isEmpty() || maxChars <= 0) return ""

        if (s.codePointCount(0, s.length) <= maxChars) return s

        val end = s.offsetByCodePoints(0, maxChars)
        return s.substring(0, end)
    }

    /** 把一段文本放进 `text='...'` 里要做的转义。 */
    private fun escapeForTree(s: String): String =
        s.replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

    /** 密码框 → 恒返回替身；普通框 → 原文。树和模型都只看这个。 */
    private fun safeText(node: AccessibilityNodeInfo, raw: String?): String =
        if (node.isPassword) MASKED_TEXT else (raw ?: "")

    private fun serializeOneNodeCompact(node: AccessibilityNodeInfo): String {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val nc = uiTreeBoundsToNormalizedCenter(rect)
        val cls = node.className?.toString()?.substringAfterLast('.') ?: "?"

        val text = escapeForTree(takeChars(safeText(node, node.text?.toString()), 40))
        val desc = escapeForTree(takeChars(node.contentDescription?.toString(), 40))
        val id = node.viewIdResourceName?.substringAfterLast('/') ?: ""

        val sb = StringBuilder()
        sb.append("class=$cls")
        if (text.isNotEmpty()) sb.append(" text='$text'")
        if (desc.isNotEmpty()) sb.append(" desc='$desc'")
        if (id.isNotEmpty()) sb.append(" id=$id")
        if (node.isPassword) sb.append(" password")

        if (nc.x >= 0 && nc.y >= 0) {
            sb.append(" norm=[${nc.x},${nc.y}]")
        } else {
            sb.append(" no_box")
        }
        if (node.isClickable) sb.append(" clickable")

        else {

            val ancestor = findClickableAncestor(node)
            if (ancestor != null) {
                try {
                    val aCls = ancestor.className?.toString()?.substringAfterLast('.') ?: "?"
                    sb.append(" tap_via=$aCls")
                } finally {
                    try { ancestor.recycle() } catch (_: Exception) {}
                }
            }
        }
        if (node.isEditable) sb.append(" editable")
        if (node.isScrollable) sb.append(" scrollable")

        if (node.isFocused) sb.append(" focused")

        if (node.isCheckable) sb.append(if (node.isChecked) " checked" else " unchecked")
        if (!node.isEnabled) sb.append(" disabled")

        if (isOpaqueContainer(cls)) sb.append(" opaque")

        if ((nc.x >= 0 && nc.y >= 0) &&
            (node.isEditable || node.isScrollable || node.isClickable || node.isCheckable)
        ) {
            val box = boundsToNormalizedBox(rect)
            sb.append(" box=[${box[0]},${box[1]},${box[2]},${box[3]}]")
        }

        if (node.isSelected) sb.append(" selected")

        val hint = escapeForTree(takeChars(node.hintText?.toString(), 30))
        if (hint.isNotEmpty()) sb.append(" hint='$hint'")
        return sb.toString()
    }

    /** 像素 rect → 归一化边界框 `[left,top,right,bottom]`（0-1000）。 */
    private fun boundsToNormalizedBox(rect: Rect): IntArray {

        val size = displaySize
        val w = size.x
        val h = size.y
        return intArrayOf(
            normalizeAxis(rect.left, w),
            normalizeAxis(rect.top, h),
            normalizeAxis(rect.right, w),
            normalizeAxis(rect.bottom, h)
        )
    }

    /** 往上找最近的可点祖先（最多 2 层）。 */
    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = null
        try {
            for (i in 1..2) {
                val parent = try {
                    (cur ?: node).parent
                } catch (e: Exception) {
                    Log.d(TAG, "getParent 失败: ${e.message}")
                    null
                } ?: return null

                cur?.let { try { it.recycle() } catch (_: Exception) {} }
                cur = parent
                if (parent.isClickable) {

                    val found = parent
                    cur = null   
                    return found
                }
            }
            return null
        } finally {

            cur?.let { try { it.recycle() } catch (_: Exception) {} }
        }
    }

    /** 内容读不到、必须退回截图的那类容器（P。 */
    private fun isOpaqueContainer(cls: String): Boolean =
        cls == "WebView" || cls == "SurfaceView" || cls == "TextureView" ||
            cls == "GLSurfaceView" || cls == "VideoView" || cls == "Canvas"

    // ── 搜索：在当前 UI 树中定位元素 ──

    /** 按文本查找元素，返回中心像素坐标。 */
    fun findNodeByText(text: String): Pair<Int, Int>? {
        val root = getRootSafely() ?: return null
        try {
            val nodes = root.findAccessibilityNodeInfosByText(text)

            try {
                val node = nodes.firstOrNull() ?: return null
                val rect = Rect()
                node.getBoundsInScreen(rect)
                return Pair(rect.centerX(), rect.centerY())
            } finally {
                for (nd in nodes) {
                    try { nd.recycle() } catch (_: Exception) {}
                }
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** 按文本查找，返回归一化中心坐标 + 像素坐标。 */
    fun findNodeByTextNormalized(text: String): NodeLocation? {
        val root = getRootSafely() ?: return null
        try {
            val nodes = root.findAccessibilityNodeInfosByText(text)

            var chosen: AccessibilityNodeInfo? = null
            try {
                for (nd in nodes) {

                    val ndText = try { nd.text?.toString()?.trim() } catch (_: Exception) { null }
                    if (chosen == null && ndText == text.trim()) {
                        chosen = nd   
                    } else {
                        try { nd.recycle() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
            try {
                val node = chosen ?: return null
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val norm = uiTreeBoundsToNormalizedCenter(rect)
                if (norm.x < 0 || norm.y < 0) {

                    return null
                }

                return NodeLocation(
                    pixelX = rect.centerX(), pixelY = rect.centerY(),
                    normX = norm.x, normY = norm.y,
                    className = node.className?.toString() ?: "",
                    text = node.text?.toString() ?: "",
                    viewId = node.viewIdResourceName ?: ""
                )
            } finally {

                try { chosen?.recycle() } catch (_: Exception) {}
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** 按 resource-id 查找元素。 */
    fun findNodeById(resourceId: String): NodeLocation? {
        val root = getRootSafely() ?: return null
        try {
            val nodes = root.findAccessibilityNodeInfosByViewId(resourceId)

            val matched = mutableListOf<AccessibilityNodeInfo>()
            try {
                for (nd in nodes) {

                    val vid = try { nd.viewIdResourceName?.toString() } catch (_: Exception) { null }
                    if (vid == resourceId) {
                        matched.add(nd)
                    } else {
                        try { nd.recycle() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
            try {
                if (matched.size != 1) {

                    return null
                }
                val node = matched[0]
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val norm = uiTreeBoundsToNormalizedCenter(rect)
                if (norm.x < 0 || norm.y < 0) {

                    return null
                }
                return NodeLocation(
                    pixelX = rect.centerX(), pixelY = rect.centerY(),
                    normX = norm.x, normY = norm.y,
                    className = node.className?.toString() ?: "",
                    text = node.text?.toString() ?: "",
                    viewId = node.viewIdResourceName ?: ""
                )
            } finally {

                for (nd in matched) { try { nd.recycle() } catch (_: Exception) {} }
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** 按 hint（输入框占位文字）查找元素补）。 */
    fun findNodeByHint(hint: String): NodeLocation? {
        val root = getRootSafely() ?: return null
        val want = hint.trim()
        var found: AccessibilityNodeInfo? = null
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_DEPTH || found != null) return
            try {
                if (node.hintText?.toString()?.trim() == want) {
                    found = AccessibilityNodeInfo.obtain(node)
                    return
                }
            } catch (_: Exception) {
            }
            val kids = try { node.childCount } catch (_: Exception) { 0 }
            for (i in 0 until kids) {
                var child: AccessibilityNodeInfo? = null
                try {
                    child = node.getChild(i)
                    if (child != null) walk(child, depth + 1)
                } catch (_: Exception) {
                } finally {

                    try { child?.recycle() } catch (_: Exception) {}
                }
            }
        }
        try {
            walk(root, 1)
            val node = found ?: return null
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val norm = uiTreeBoundsToNormalizedCenter(rect)
            if (norm.x < 0 || norm.y < 0) {

                return null
            }
            val loc = NodeLocation(
                pixelX = rect.centerX(), pixelY = rect.centerY(),
                normX = norm.x, normY = norm.y,
                className = node.className?.toString() ?: "",
                text = node.text?.toString() ?: "",
                viewId = node.viewIdResourceName ?: ""
            )
            return loc
        } finally {

            try { found?.recycle() } catch (_: Exception) {}
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** 按 contentDescription 查找元素。 */
    fun findNodeByDesc(desc: String): NodeLocation? {
        val root = getRootSafely() ?: return null
        try {
            val node = findNodeByDescRecursive(root, desc) ?: return null
            try {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val norm = uiTreeBoundsToNormalizedCenter(rect)
                if (norm.x < 0 || norm.y < 0) {

                    return null
                }
                return NodeLocation(
                    pixelX = rect.centerX(), pixelY = rect.centerY(),
                    normX = norm.x, normY = norm.y,
                    className = node.className?.toString() ?: "",
                    text = node.text?.toString() ?: "",
                    viewId = node.viewIdResourceName ?: ""
                )
            } finally {
                try { node.recycle() } catch (_: Exception) {}
            }
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    private fun findNodeByDescRecursive(node: AccessibilityNodeInfo, desc: String): AccessibilityNodeInfo? {

        val d = node.contentDescription?.toString()?.trim()
        if (d != null && d.equals(desc.trim(), ignoreCase = true)) {
            return AccessibilityNodeInfo.obtain(node)
        }
        for (i in 0 until node.childCount) {

            var child: AccessibilityNodeInfo? = null
            try {
                child = node.getChild(i)
                if (child != null) {
                    val found = findNodeByDescRecursive(child, desc)
                    if (found != null) return found
                }
            } catch (_: Exception) {

            } finally {
                try { child?.recycle() } catch (_: Exception) {}
            }
        }
        return null
    }

    /** ds 按名定位的统一入口（把三个一直零调用的查找函数接进来）。 */
    fun locateForDs(query: String): NodeLocation? {
        val q = query.trim()
        if (q.isEmpty()) return null


        findNodeByTextNormalized(q)?.let { return it }


        findNodeByHint(q)?.let { return it }


        findNodeByDesc(q)?.let { return it }


        findNodeById(q)?.let { return it }
        if (!q.contains(":")) {

            val pkg = try {
                val r = getRootSafely()
                try {
                    r?.packageName?.toString()
                } finally {
                    try { r?.recycle() } catch (_: Exception) {}
                }
            } catch (_: Exception) {
                null
            }
            if (!pkg.isNullOrBlank()) {
                findNodeById("$pkg:id/$q")?.let { return it }
            }
        }
        return null
    }

    /** 按名定位的**带歧义判断**版本，`locateForDs` 的加强版。 */
    fun locateForDsDetailed(query: String): DsLocateResult {
        val q = query.trim()
        if (q.isEmpty()) return DsLocateResult(DsLocateStatus.MISS, null, 0)


        val candidates = try {
            countVisibleNameMatches(q)
        } catch (e: Exception) {
            Log.w(TAG, "locateForDs 数候选失败（当成不确定处理，不猜）: ${e.message}")
            return DsLocateResult(DsLocateStatus.AMBIGUOUS, null, -1)
        }

        if (candidates < 0) {
            Log.w(TAG, "locateForDs 数不出候选（读不到界面）⇒ 当成不确定，不猜")
            return DsLocateResult(DsLocateStatus.AMBIGUOUS, null, -1)
        }
        if (candidates > 1) {
            Log.i(TAG, "locateForDs：「$q」命中 $candidates 个，判为歧义不点")
            return DsLocateResult(DsLocateStatus.AMBIGUOUS, null, candidates)
        }

        locateForDs(query)?.let {
            return DsLocateResult(DsLocateStatus.HIT, it, 1)
        }
        return DsLocateResult(DsLocateStatus.MISS, null, 0)
    }

    /** 数「可见、且 `text` / `hint` / `contentDescription` 任一**完全等于** … */
    private fun countVisibleNameMatches(text: String): Int {

        val root = getRootSafely() ?: return -1
        val want = text.trim()
        var n = 0

        var walkBroken = false
        fun walk(node: AccessibilityNodeInfo?, depth: Int) {

            if (node == null || depth > MAX_DEPTH || n >= 20) return
            try {
                val t = node.text?.toString()?.trim()
                val h = node.hintText?.toString()?.trim()
                val d = node.contentDescription?.toString()?.trim()

                val hit = (t == want) ||
                    (h == want) ||
                    (d != null && d.equals(want, ignoreCase = true))
                if (hit) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) n++
                }
            } catch (_: Exception) {
                walkBroken = true
            }
            val kids = try { node.childCount } catch (_: Exception) { walkBroken = true; 0 }
            for (i in 0 until kids) {
                var child: AccessibilityNodeInfo? = null
                try {
                    child = node.getChild(i)
                    if (child != null) walk(child, depth + 1)
                } catch (_: Exception) {
                    walkBroken = true
                } finally {

                    try { child?.recycle() } catch (_: Exception) {}
                }
            }
        }
        try {
            walk(root, 1)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
        return if (walkBroken) -1 else n
    }

    /** 按类名查找所有匹配元素。 */
    fun findNodesByClass(className: String): List<NodeLocation> {
        val root = getRootSafely() ?: return emptyList()
        val results = mutableListOf<NodeLocation>()
        try {
            findNodesByClassRecursive(root, className, results)
        } finally {
            try { root.recycle() } catch (_: Exception) {}
        }
        return results
    }

    private fun findNodesByClassRecursive(
        node: AccessibilityNodeInfo,
        className: String,
        results: MutableList<NodeLocation>
    ) {
        if (results.size >= MAX_NODES) return
        val cls = node.className?.toString() ?: ""
        if (cls.contains(className, ignoreCase = true)) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val norm = uiTreeBoundsToNormalizedCenter(rect)

            if (norm.x >= 0 && norm.y >= 0) {
                results.add(NodeLocation(
                    pixelX = rect.centerX(), pixelY = rect.centerY(),
                    normX = norm.x, normY = norm.y,
                    className = cls,
                    text = node.text?.toString() ?: "",
                    viewId = node.viewIdResourceName ?: ""
                ))
            }
        }
        for (i in 0 until node.childCount) {
            if (results.size >= MAX_NODES) break

            var child: AccessibilityNodeInfo? = null
            try {
                child = node.getChild(i)
                if (child != null) findNodesByClassRecursive(child, className, results)
            } catch (_: Exception) {

            } finally {
                try { child?.recycle() } catch (_: Exception) {}
            }
        }
    }

    // ── 操作：在当前 UI 树上执行动作 ──

    /** 对当前聚焦的节点执行 click action。 */
    fun clickNode(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            Log.w(TAG, "clickNode 失败: ${e.message}")
            false
        }
    }

    /** 长按节点。 */
    fun longClickNode(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        } catch (e: Exception) {
            Log.w(TAG, "longClickNode 失败: ${e.message}")
            false
        }
    }

    /** 对可滚动的节点向上滚动。 */
    fun scrollForward(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } catch (e: Exception) {
            Log.w(TAG, "scrollForward 失败: ${e.message}")
            false
        }
    }

    /** 对可滚动的节点向下滚动。 */
    fun scrollBackward(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } catch (e: Exception) {
            Log.w(TAG, "scrollBackward 失败: ${e.message}")
            false
        }
    }

    /** 向可编辑节点注入文本（不经过系统剪贴板！ */
    fun setTextDirect(node: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            val args = android.os.Bundle()
            args.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text
            )
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            Log.w(TAG, "setTextDirect 失败: ${e.message}")
            false
        }
    }

    /** 向**当前焦点**的可编辑输入框写入文本，走 ACTION_SET_TEXT。 */
    fun setTextToFocusedInput(text: String): Boolean {
        val root = getRootSafely() ?: return false
        var target: AccessibilityNodeInfo? = null
        try {
            target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (target == null) {

                target = findFirstEditable(root)
            }
            if (target == null) {
                Log.w(TAG, "setTextToFocusedInput: 当前没有聚焦的输入框")
                return false
            }
            val ok = setTextDirect(target, text)
            if (!ok) {
                Log.w(TAG, "setTextToFocusedInput: ACTION_SET_TEXT 被拒（${target.className}）")
            }
            return ok
        } catch (e: Exception) {
            Log.w(TAG, "setTextToFocusedInput 失败: ${e.javaClass.simpleName} ${e.message}")
            return false
        } finally {

            if (target != null && target !== root) {
                try { target.recycle() } catch (_: Exception) {}
            }
            try { root.recycle() } catch (_: Exception) {}
        }
    }

    /** 深度优先找第一个 isEditable && isFocused 的节点。 */
    private fun findFirstEditable(node: AccessibilityNodeInfo, depth: Int = 0): AccessibilityNodeInfo? {
        if (depth > MAX_DEPTH) return null
        try {
            if (node.isEditable && node.isFocused) return node
        } catch (_: Exception) {
            return null
        }
        val count = try { node.childCount } catch (_: Exception) { 0 }
        for (i in 0 until count) {
            var child: AccessibilityNodeInfo? = null
            var handedOff = false
            try {
                child = node.getChild(i) ?: continue
                val hit = findFirstEditable(child, depth + 1)
                if (hit != null) {

                    handedOff = true
                    return hit
                }
            } catch (_: Exception) {

            } finally {
                if (child != null && !handedOff) {
                    try { child.recycle() } catch (_: Exception) {}
                }
            }
        }
        return null
    }

    // ── 内部工具 ──

    /** 安全获取根节点。 */
    private fun getRootSafely(): AccessibilityNodeInfo? {
        for (attempt in 1..3) {
            try {
                val root = rootInActiveWindow
                if (root != null) return root
                Log.d(TAG, "getRoot 返回 null，第 $attempt 次重试")
                Thread.sleep(30)
            } catch (e: Exception) {
                Log.w(TAG, "getRoot 异常(attempt $attempt): ${e.message}")
            }
        }
        Log.w(TAG, "getRoot 连续 3 次失败，当前无活跃窗口")
        return null
    }

    /** 像素 rect → 归一化中心点（0-1000）。 */
    private fun uiTreeBoundsToNormalizedCenter(rect: Rect): Point {

        if (rect.width() <= 0 || rect.height() <= 0) return Point(-1, -1)
        val cx = (rect.left + rect.right) / 2
        val cy = (rect.top + rect.bottom) / 2

        val size = displaySize
        return Point(
            normalizeAxis(cx, size.x),
            normalizeAxis(cy, size.y)
        )
    }

    /** 判断节点是否值得发给安知。 */
    private fun isInterestingNode(node: AccessibilityNodeInfo): Boolean {
        val hasText = !node.text.isNullOrBlank()
        val hasDesc = !node.contentDescription.isNullOrBlank()

        val hasHint = !node.hintText.isNullOrBlank()
        val isInteractive = node.isClickable || node.isLongClickable
                || node.isEditable || node.isCheckable
                || node.isScrollable
                || node.isSelected
        if (!(hasText || hasDesc || hasHint || isInteractive)) return false


        val rect = Rect()
        node.getBoundsInScreen(rect)
        return rect.width() > 0 && rect.height() > 0
    }
}

/** UI 树节点定位信息。 */
data class NodeLocation(
    val pixelX: Int,
    val pixelY: Int,
    val normX: Int,
    val normY: Int,
    val className: String,
    val text: String,
    val viewId: String
)

/** `locateForDsDetailed` 的三种结局（见该函数注释）。 */
enum class DsLocateStatus {
    /** 唯一命中，可以点 */
    HIT,
    /** 命中多个，**不点**，交给调用方决定（退回 VPS 中转看整棵树） */
    AMBIGUOUS,
    /** 一个都没命中 */
    MISS
}

/** 按名定位的结果。 */
data class DsLocateResult(
    val status: DsLocateStatus,
    val location: NodeLocation?,
    val candidateCount: Int
)
