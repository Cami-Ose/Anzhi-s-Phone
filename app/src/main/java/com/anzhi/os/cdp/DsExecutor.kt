package com.anzhi.os.cdp

import android.content.Context
import android.util.Log
import android.view.Display
import com.anzhi.os.AnzhiAccessibility
import com.anzhi.os.AnzhiManagerService
import com.anzhi.os.action.ActionExecutor
import com.anzhi.os.action.AnzhiAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** DS 执行器（M2）—— 手机端把 VPS 返回的工具调用(tool_calls)翻译成手机操作并回传结果。 */
class DsExecutor(
    override val context: Context,
    private val actionExecutor: ActionExecutor,
    private val onPopContent: (title: String?, text: String?, html: String?) -> Unit,
) : DsToolHost {
    /** 截图通道：AnzhiCore 优先、screencap 兜底、超限降质。UI 树读取回指本类。 */
    private val shots by lazy { DsShots(context) { readUiTreeText() } }

    /** ds_act / ds_act_batch 的执行体（在 cdp/DsAct.kt）。 */
    private val dsAct by lazy { DsActRunner(this) }

    /** ds_sequence 的执行体（在 cdp/DsSequence.kt）。 */
    private val dsSeq by lazy { DsSequenceRunner(this) }

    companion object {
        private const val TAG = "DsExecutor"
        /** get_ui_tree 回传上限（字符）。 */
        private const val MAX_UI_TREE_CHARS = 60_000

        /** UI 树回传文本的固定尾巴。 */
        private const val TREE_FOOTER =
            "提示：norm=[x,y] 是 0-1000 归一化中心点，可直接当 action{tap,x,y} 用；点完要重新读一次树。"

        /** 点完之后等界面反应多久再去读树（毫秒）。 */
        private const val TAP_SETTLE_MS = 450L

        /** 点击生效验证的最多重试次数（含第一次）。 */
        private const val TAP_VERIFY_MAX_ATTEMPTS = 2

        /** 判定"点这一下到底生效没有"的结果。 */
        internal enum class TapEffect { Changed, Unchanged, Unknown }

        /** 比较点击前后两棵树，判断这一下有没有生效（纯函数，不碰 Android）。 */
        internal fun judgeTapEffect(before: String?, after: String?): TapEffect {

            if (before == null || after == null) return TapEffect.Unknown
            if (before.startsWith("ERROR:") || after.startsWith("ERROR:")) return TapEffect.Unknown

            if (before.isBlank() || after.isBlank()) return TapEffect.Unknown
            return if (stabilizeTreeText(before) == stabilizeTreeText(after)) {
                TapEffect.Unchanged
            } else {
                TapEffect.Changed
            }
        }

        /** 把树文本里**跟"这一下点没点进去"无关**的部分抹掉，剩下用于比较的骨架。 */
        internal fun stabilizeTreeText(text: String): String {
            val volatileField = Regex(
                """\b(elapsed_ms|node_count|timestamp|time)=\S+"""
            )

            val volatileText = Regex(
                """text='(\d{1,2}:\d{2}(:\d{2})?|\d{1,3}%|\d{4}-\d{2}-\d{2}|""" +
                """\d+\s*(分钟|秒钟|小时|天|秒|周|个月)前)'"""
            )
            return text
                .replace(volatileField, "$1=*")
                .replace(volatileText, "text='*'")
                .trim()
        }

        /** 批量执行的上限。 */
        private const val DS_BATCH_MAX_STEPS = 3

        /** ★ 中转模型（DS）只允许这几种动作（**硬白名单，不听 VPS 的**）；单步/批量/序列共用一道门。 */
        internal val DS_ALLOWED_TYPES = setOf("tap", "long_press", "swipe", "back", "home")

        /** 步子之间的间隔（毫秒）：别让两次注入挤在同一帧里被当成一次手势 */
        private const val DS_BATCH_STEP_GAP_MS = 120L

        // ── 回退状态机（纯逻辑，抽出来是为了能用假树验） ──

        internal enum class Fallback {
            /** 本地已命中，直接点（不联网） */
            TapLocal,
            /** 命中多个，不猜，交给 VPS 看整棵树 */
            AskVps,
            /** 树读不到任何节点 ⇒ 直接用截图，别浪费一次 20 秒往返 */
            UseScreenshot,
            /** 模型说没有 + 界面有 opaque 区域 ⇒ 东西可能在读不到的那块里，用截图 */
            ScreenshotForOpaque,
            /** 模型说没有 + 树完整可读 ⇒ 真的没有，别重试 */
            ReportAbsent,
            /** 传输层坏了（网关不通/超时）⇒ 退回 get_ui_tree + action */
            TransportError,
        }

        /** 决定 ds_act 该走哪条路（纯函数，只看传入的事实，不碰 I/O）。 */
        internal fun decideFallback(
            locateStatus: String?,
            tree: String,
            remoteError: String?,
        ): Fallback {

            if (locateStatus == "HIT") return Fallback.TapLocal

            if (tree.startsWith("ERROR:")) return Fallback.UseScreenshot
            if (tree.startsWith("ok:") && tree.contains("node_count=0")) {
                return Fallback.UseScreenshot
            }

            if (remoteError == null) return Fallback.AskVps

            if (remoteError == "model found no target") {
                return if (tree.contains(" opaque")) {
                    Fallback.ScreenshotForOpaque
                } else {
                    Fallback.ReportAbsent
                }
            }

            return Fallback.TransportError
        }

        /** 每一步执行后等界面**稳定**再回读的时长（毫秒，补）。 */
        private const val DS_BATCH_SETTLE_MS = 250L

        /** 序列模式（跨界面多步任务）最多推进几步。 */
        private const val DS_SEQUENCE_MAX_STEPS = 8

        /** 序列模式里连续几步**界面没变化**就判定卡住、停。 */
        private const val DS_SEQUENCE_STUCK_LIMIT = 2

        /** `ds_sequence` 的总时长上限（毫秒）。 */
        private const val DS_SEQUENCE_MAX_TOTAL_MS = 180_000L

        /** 界面指纹：把「包名 + 全部节点行」压成一个短串，用来判断**界面到底变没变**。 */
        internal fun interfaceFingerprint(app: String, lines: List<String>): String {
            var h = 17L
            h = h * 31 + app.hashCode().toLong()
            for (line in lines) {

                h = h * 31 + stabilizeTreeText(line).hashCode().toLong()
            }
            return "${lines.size}:$h"
        }

        /** 空树的统一回执（`readUiTreeText` 和 `readUiTreeTextWithFingerprint… */
        private fun emptyTreeText(app: String): String =
            "ok: app=$app node_count=0 —— 这个界面没有可读节点" +
                "（多半是自绘控件/游戏/WebView，或锁屏）⇒ 请改用 screenshot"


        /** 三种 ds 模式共用的前置闸：无障碍服务没连上就别再往下走。 */
        private fun a11yUnavailableOrNull(): String? =
            if (AnzhiAccessibility.instance == null) A11Y_DOWN else null

        /** 无障碍服务未连上的统一回执（只此一份） */
        private const val A11Y_DOWN =
            "ERROR: 无障碍服务没连上（instance=null）⇒ 请改用 screenshot"

        fun readUiTreeText(): String {
            val (tree, why) = readCompactTree("get_ui_tree")
            if (tree == null) {
                return "ERROR: ${why ?: "读不到界面"}⇒ 请改用 screenshot"
            }
            val nodes = tree.optJSONArray("nodes")
            val n = nodes?.length() ?: 0
            if (n == 0) return emptyTreeText(tree.optString("app"))
            val truncated = truncatedNote(tree, n)
            val header = "ok: app=${tree.optString("app")} node_count=$n$truncated" +
                " elapsed_ms=${tree.optInt("elapsed_ms")}\n"
            val lines = ArrayList<String>(n)

            if (nodes != null) {
                for (i in 0 until n) lines.add(nodes.optString(i))
            }
            Log.i(TAG, "get_ui_tree 成功: app=${tree.optString("app")} nodes=$n truncated=${tree.optBoolean("truncated")}")
            val (text, charCut) = renderTreeText(header, lines, MAX_UI_TREE_CHARS, TREE_FOOTER)
            return if (charCut > 0) {
                text.replaceFirst("node_count=$n", "node_count=$n char_cut=$charCut")
            } else {
                text
            }
        }

        /** 只取当前界面的**指纹**（包名 + 节点行哈希），不拼给模型看的大段文本。 */
        internal fun uiTreeFingerprint(): String? {

            val tree = readCompactTree("批量回读").first ?: return null
            val nodes = tree.optJSONArray("nodes") ?: return null
            val n = nodes.length()

            if (n == 0) return null
            val lines = ArrayList<String>(n)
            for (i in 0 until n) lines.add(nodes.optString(i))
            return interfaceFingerprint(tree.optString("app"), lines)
        }

        /** 读一次紧凑树。 */
        private fun readCompactTree(reason: String): Pair<JSONObject?, String?> {
            val a11y = AnzhiAccessibility.instance
            if (a11y == null) {
                Log.w(TAG, "$reason：无障碍服务没连上（instance=null）")
                return null to "无障碍服务没连上（instance=null）"
            }
            val tree = try {
                a11y.getUITreeCompact()
            } catch (e: Exception) {
                Log.e(TAG, "$reason：读树异常 ⇒ ${briefErr(e)}")
                return null to "读 UI 树失败（${briefErr(e)}）"
            }
            if (tree.has("error")) {
                val why = tree.optString("error", "no_root")
                Log.w(TAG, "$reason：拿不到根节点 ⇒ $why")
                return null to "拿不到根节点（$why）"
            }
            return tree to null
        }

        /** 一次读树同时拿到「给模型的文本」和「指纹」，给批量开头用。 */
        internal fun readUiTreeTextWithFingerprint(): Pair<String, String?> {

            val (tree, why) = readCompactTree("批量读树")
            if (tree == null) {
                return "ERROR: ${why ?: "读不到界面"}⇒ 请改用 screenshot" to null
            }
            val app = tree.optString("app")
            val nodes = tree.optJSONArray("nodes")
            val n = nodes?.length() ?: 0
            val lines = ArrayList<String>(n)
            if (nodes != null) {
                for (i in 0 until n) lines.add(nodes.optString(i))
            }
            val fp = if (n == 0) null else interfaceFingerprint(app, lines)
            if (n == 0) {

                return emptyTreeText(app) to null
            }
            val truncated = truncatedNote(tree, n)
            val header = "ok: app=$app node_count=$n$truncated elapsed_ms=${tree.optInt("elapsed_ms")}\n"

            val (text, charCut) = renderTreeText(header, lines, MAX_UI_TREE_CHARS, TREE_FOOTER)
            val fixed = if (charCut > 0) {
                text.replaceFirst(
                    "node_count=$n",
                    "node_count=$n char_cut=$charCut",
                )
            } else {
                text
            }
            return fixed to fp
        }

        /** 拼「表头 + 每节点一行」，超字符上限就截断。 */
        internal fun renderTreeText(
            header: String,
            lines: List<String>,
            maxChars: Int,
            footer: String = "",
        ): Pair<String, Int> {
            val sb = StringBuilder(header)
            var chars = sb.length

            val reserve = 64 + footer.length
            val budget = (maxChars - reserve).coerceAtLeast(header.length)
            for (i in lines.indices) {
                val line = lines[i]

                if (chars + line.length + 1 > budget) {
                    sb.append("…(还有 ").append(lines.size - i).append(" 个节点没给，超出回传上限)")
                    return sb.append(footer).toString() to (lines.size - i)
                }
                sb.append(line).append('\n')
                chars += line.length + 1
            }
            return sb.append(footer).toString() to 0
        }

        /** 异常 → 一句能回给模型看的话：`类型: 消息`。 */
        private fun briefErr(e: Throwable): String {
            val t = e.javaClass.simpleName.ifBlank { "throwable" }
            val m = e.message?.takeIf { it.isNotBlank() } ?: return t
            return "$t: $m"
        }

        /** 截断提示：按**原因**说，别一律叫"滚动再读"。 */
        private fun truncatedNote(tree: JSONObject, n: Int): String {
            if (!tree.optBoolean("truncated", false)) return ""
            return when (tree.optString("truncated_by")) {

                "depth" -> " truncated=true(层级超过上限，最深的几层没给，已给 $n 个 —— " +
                    "滚动没用，改用按文字/按 id 直接定位)"
                "timeout" -> " truncated=true(读树超时，只给了前 $n 个 —— 重试一次或换个更简单的界面)"

                else -> " truncated=true(只给了前 $n 个，滚动或换搜索后再读)"
            }
        }
    }

    /** 报给模型的屏幕像素尺寸（真实整屏，不含应用可用区域的裁剪）。 */
    private fun screenJsonInternal(): JSONObject = JSONObject().apply {
        val dm = context.getSystemService(android.content.Context.DISPLAY_SERVICE)
            as android.hardware.display.DisplayManager
        val metrics = android.util.DisplayMetrics()
        val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        if (display != null) display.getRealMetrics(metrics)
        if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
            put("w", metrics.widthPixels)
            put("h", metrics.heightPixels)
            put("source", "real_screen")
        } else {

            Log.w(TAG, "screenJson 退回 displayMetrics 口径 —— 可能与 norm/box 不同源")
            put("w", context.resources.displayMetrics.widthPixels)
            put("h", context.resources.displayMetrics.heightPixels)
            put("source", "app_area")
            put("note", "这组 w/h 是应用可用区域（已扣状态栏/导航栏），和 norm=[x,y] 的整屏口径" +
                "不是同一个参照系。用它算滑动起止点会偏；能不用就不用，优先按 norm 直接给坐标。")
        }
    }

    /** 执行一个工具调用，返回给 VPS 的 tool_result 文本。 */
    suspend fun execute(toolCall: ToolCall): String = withContext(Dispatchers.IO) {
        try {
            when (toolCall.name) {
                "action" -> executeActionTool(toolCall)
                "launch_app" -> executeActionTool(toolCall, forcedActionType = "open_app")

                "call" -> executeCallTool(toolCall)
                "set_alarm" -> executeSystemTool(toolCall, "set_alarm")
                "create_note" -> executeSystemTool(toolCall, "create_note")
                "send_sms" -> executeSystemTool(toolCall, "send_sms")
                "add_event" -> executeSystemTool(toolCall, "add_event")
                "navigate" -> executeSystemTool(toolCall, "navigate")
                "media_control" -> executeSystemTool(toolCall, "media_control")
                "torch" -> executeSystemTool(toolCall, "torch")
                "set_volume" -> executeSystemTool(toolCall, "set_volume")
                "clipboard" -> executeSystemTool(toolCall, "clipboard")
                "share_or_open" -> executeSystemTool(toolCall, "share_or_open")
                "find_contact" -> executeSystemTool(toolCall, "find_contact")
                "set_brightness" -> executeSystemTool(toolCall, "set_brightness")
                "device_status" -> executeSystemTool(toolCall, "device_status")
                "read_info_board" -> executeSystemTool(toolCall, "read_info_board")
                "where_am_i" -> executeSystemTool(toolCall, "where_am_i")
                "recent_notifications" -> executeSystemTool(toolCall, "recent_notifications")
                "app_info" -> executeSystemTool(toolCall, "app_info")
                "open_app_settings" -> executeSystemTool(toolCall, "open_app_settings")
                "take_photo" -> executeSystemTool(toolCall, "take_photo")
                "look_gallery" -> executeSystemTool(toolCall, "look_gallery")
                "body_read" -> executeSystemTool(toolCall, "body_read")
                "look_track" -> executeSystemTool(toolCall, "look_track")
                "speak" -> executeSpeakTool(toolCall)
                "pop_content" -> executePopContentTool(toolCall)
                "screenshot" -> shots.executeScreenshotTool()
                "get_ui_tree" -> shots.executeUiTreeTool()
                "listen" -> executeListenTool(toolCall)

                "ds_act" -> executeDsActTool(toolCall)

                "ds_act_batch" -> executeDsActBatchTool(toolCall)

                "ds_sequence" -> executeDsSequenceTool(toolCall)
                else -> "ERROR: unknown tool ${toolCall.name}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "执行工具 ${toolCall.name} 异常: ${briefErr(e)}")
            "ERROR: ${briefErr(e)}"
        }
    }

    // ── action / launch_app ──

    /** 执行 action 类工具。 */
    private suspend fun executeActionTool(toolCall: ToolCall, forcedActionType: String? = null): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val action = AnzhiAction.fromMap(buildActionMap(args, forcedActionType))

        val fpBefore = if (action.affectsUi()) uiTreeFingerprint() else null
        val body = runActionInternal(action)
        return if (fpBefore != null && body.startsWith("ok:")) {
            body + verifyAfterAction(fpBefore)
        } else {
            body
        }
    }

    /** 这几类动作会改界面，执行后值得回读一次；其余（wait/finish/speak…）不必花那一趟。 */
    private fun AnzhiAction.affectsUi(): Boolean = when (this) {
        is AnzhiAction.Tap, is AnzhiAction.LongPress, is AnzhiAction.Swipe,
        is AnzhiAction.KeyEvent, is AnzhiAction.TypeText -> true
        else -> false
    }

    /** 把 tool_call args 组装成 AnzhiAction.fromMap 期望的扁平 Map。 */
    private fun buildActionMap(args: JSONObject, forcedActionType: String?): Map<String, Any?> {
        val merged = LinkedHashMap<String, Any?>()
        args.keys().forEach { key -> merged[key] = normalizeValue(args.opt(key)) }
        args.optJSONObject("params")?.let { params ->
            params.keys().forEach { key -> merged[key] = normalizeValue(params.opt(key)) }
        }
        if (forcedActionType != null) {
            merged["action_type"] = forcedActionType
        }

        if (merged["action_type"] == "open_app" && !merged.containsKey("app_name") && merged["name"] is String) {
            merged["app_name"] = merged["name"]
        }
        return merged
    }

    /** org.json 值 → Kotlin 值：JSONArray → List<*>，便于 fromMap 的类型分支识别 */
    override fun normalizeValue(value: Any?): Any? = when (value) {

        org.json.JSONObject.NULL -> null
        is org.json.JSONArray -> {
            val list = mutableListOf<Any?>()
            for (i in 0 until value.length()) list.add(normalizeValue(value.opt(i)))
            list
        }

        is org.json.JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            val ks = value.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                m[k] = normalizeValue(value.opt(k))
            }
            m
        }
        else -> value
    }

    /** 通过全局事务锁执行单个动作，返回给 VPS 的结果文本 */
    private suspend fun runActionInternal(action: AnzhiAction): String {
        val result = actionExecutor.executeLocked(action)
        return if (result.success) {
            "ok: ${result.detail}"
        } else {
            "FAILED: ${result.detail}"
        }
    }

    // ── ds_act ──

    /** ds_act：按名字定位，本地命中就直接点，否则问中转。 */
    private suspend fun executeDsActTool(toolCall: ToolCall): String =
        dsAct.executeAct(toolCall)

    /** 动作执行完，回读界面确认**真的发生了什么**。 */
    private suspend fun verifyAfterAction(fpBefore: String?): String {

        if (fpBefore == null) return ""
        delay(DS_BATCH_SETTLE_MS)

        val fpAfter = uiTreeFingerprint()
        return when (judgeTapEffect(fpBefore, fpAfter)) {
            TapEffect.Unchanged ->
                "（界面没有任何变化 —— 可能没生效：点空了、按钮是禁用的、或这个操作本来就不改界面）"
            TapEffect.Changed -> "（界面已变化）"
            TapEffect.Unknown -> "（执行后读不到界面，无法确认是否生效）"
        }
    }

    /** 点击 + 生效确认 + 没生效就重试。 */
    private suspend fun tapWithVerify(normX: Int, normY: Int): String =
        dsAct.tapWithVerify(normX, normY)

    // ── ds_act_batch ──

    /** ds_act_batch：一次往返执行 1~3 个连续动作。 */
    private suspend fun executeDsActBatchTool(toolCall: ToolCall): String =
        dsAct.executeBatch(toolCall)

    // ── ds_sequence（跨界面多步） ──

    /** ds_sequence：一条指令跑完整条跨界面流程。 */
    private suspend fun executeDsSequenceTool(toolCall: ToolCall): String =
        dsSeq.executeSequence(toolCall)

    /** 序列模式的收尾文案。 */

    /** 请求 VPS 的 ds 批量中转：`POST {网关}/api/ds/act`，body 里带 `batch=true`。 */
    private fun requestDsActionBatch(task: String, uiTree: String, maxSteps: Int): JSONObject? =
        DsTransport.post(context, "ds_act_batch") { body ->
            body.put("task", task)
            body.put("ui_tree", uiTree.take(MAX_UI_TREE_CHARS))
            body.put("batch", true)
            body.put("max_steps", maxSteps)
            body.put("screen", screenJsonInternal())
        }

    /** 请求 VPS 的 ds 中转：`POST {网关}/api/ds/act`，头带网关令牌。 */
    private fun requestDsActionFromVps(task: String, uiTree: String): JSONObject? =
        DsTransport.post(context, "ds_act") { body ->
            body.put("task", task)
            body.put("ui_tree", uiTree.take(MAX_UI_TREE_CHARS))
            body.put("screen", screenJsonInternal())
        }

    // ── speak ──

    /** speak：交给 ActionExecutor 的 AnzhiAction.Speak 执行（onSpeak 已在注入的 */
    private suspend fun executeSpeakTool(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val text = args.optString("text", "")
        if (text.isBlank()) return "ERROR: speak 缺少 text"
        val voice = args.optString("voice", "")
        val emotion = args.optString("emotion", "neutral")
        return runActionInternal(AnzhiAction.Speak(text = text, voice = voice, emotion = emotion))
    }

    // ── call ──

    /** call：打电话，P4「能直调的绝不模拟点击」第一条）。 */
    private suspend fun executeCallTool(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val number = (args.optString("number", "")
            .ifBlank { args.optString("phone", "") }
            .ifBlank { args.optString("tel", "") }).trim()
        if (number.isBlank()) return "ERROR: call 缺少 number"
        val result = runActionInternal(AnzhiAction.Call(number = number))
        val say = args.optString("say", "").trim()
        if (say.isBlank()) return result

        var state = com.anzhi.os.AnzhiVoiceOut.callPreciseState
        if (state != 0) {

            for (i in 0 until 60) {
                if (state == 1) break
                kotlinx.coroutines.delay(500)
                state = com.anzhi.os.AnzhiVoiceOut.callPreciseState
            }
        }
        return when {
            state == 0 -> "$result（注意：只拨出去了，`say` 一个字都没说 —— 这台机上没有「已接通」的精确判据" +
                "（READ_PRECISE_PHONE_STATE 要刷镜像才生效）。等主人刷完机这条才能用。）"
            state == 1 -> {
                val ok = com.anzhi.os.AnzhiVoiceOut.speakIntoCall(context, say, "")
                if (ok) "$result（并已接通，`say` 已说进电话里）"
                else "$result（已接通，但 `say` 没说出去：合成或写上行失败，看 logcat「通话上行」）"
            }
            else -> "$result（注意：只拨出去了，`say` 没说 —— 等了 30 秒还没接通，" +
                "对方可能没接。要挂断就说 finish，别干等。）"
        }
    }

    // ── pop_content ──

    /**
     * 系统原子能力的统一入口：工具名 → `AnzhiAction`，走同一条执行通路。
     *
     * 为什么不各写一个 `executeXxxTool`：这六个都是「读参数 → 造动作 → 跑」，
     * 分六份只是六份重复的参数名兜底。分发本身在 `AnzhiAction.fromMap` 里，
     * 这里只负责把 JSON 摊成 map。
     */
    private suspend fun executeSystemTool(toolCall: ToolCall, actionType: String): String {
        val args = try {
            JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        } catch (e: Exception) {
            return "ERROR: $actionType 参数不是合法 JSON（${briefErr(e)}）"
        }
        val map = HashMap<String, Any?>()
        for (key in args.keys()) {
            map[key] = args.opt(key)
        }
        map["type"] = actionType

        val action = try {
            AnzhiAction.fromMap(map)
        } catch (e: IllegalArgumentException) {
            return "ERROR: $actionType 参数不合法：${e.message}"
        }
        if (action is AnzhiAction.Fail) {
            return "ERROR: $actionType 没做成：${action.reason}"
        }
        return try {
            runActionInternal(action)
        } catch (e: Exception) {
            "ERROR: $actionType 执行失败：${briefErr(e)}"
        }
    }    /** pop_content：调 onPopContent 弹内容卡片（ChatActivity 用 Dialog 渲染… */
    private suspend fun executePopContentTool(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val title = if (args.has("title") && !args.isNull("title")) args.optString("title") else null
        val text = if (args.has("text") && !args.isNull("text")) args.optString("text") else null
        val html = if (args.has("html") && !args.isNull("html")) args.optString("html") else null
        if (title == null && text == null && html == null) {
            return "ERROR: pop_content 缺少 title/text/html"
        }
        onPopContent(title, text, html)
        return "ok"
    }

    // ── listen ──

    /**
     * 她自己听一次。
     *
     * 结论由她自己写：给了 `conclusion` 就落记忆，没给就只回「录到了」并明说没落 ——
     * 回一个看着像成功的空壳最坏。
     */
    private suspend fun executeListenTool(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val seconds = args.optInt("seconds", com.anzhi.os.hardware.AnzhiMicProbe.DEFAULT_SECONDS)
        val conclusion = args.optString("conclusion", "").trim()

        val clip = com.anzhi.os.hardware.AnzhiMicProbe.listen(context, seconds)
            ?: return "ERROR: 没听成（屏幕亮着 / 没有录音权限 / 麦克风读不到）。屏幕熄了再试。"

        // 工具结果只能回文字，音频放暂存处 → 下一轮挂成带 audio 的 user 消息
        com.anzhi.os.hardware.AnzhiPendingAudio.put(clip.wav, clip.seconds)

        if (conclusion.isEmpty()) {
            return "录了 ${clip.seconds} 秒（${clip.bytes} 字节 WAV），音频跟着下一轮一起发给你自己去听。" +
                "但没给 conclusion ⇒ 这次不落记忆：听完再写一句你听到什么，否则下次等于没听。"
        }

        val where = runCatching { com.anzhi.os.hardware.AnzhiLocationProbe.describe() }
            .getOrDefault("").takeIf { it.isNotBlank() && it != "未知" }.orEmpty()

        val stored = com.anzhi.os.hardware.AnzhiHearLog.remember(
            context = context,
            conclusion = conclusion,
            seconds = clip.seconds,
            atMs = System.currentTimeMillis(),
            where = where,
        )
        return if (stored) {
            "录了 ${clip.seconds} 秒，音频跟着下一轮发给你听；结论已进记忆库：${conclusion.take(120)}"
        } else {
            "录了 ${clip.seconds} 秒，音频跟着下一轮发给你听；但结论没落进记忆库" +
                "（网关没配或记忆库没收）⇒ 下次唤醒不会知道这次听过。"
        }
    }

    // ── DsToolHost：给 cdp/DsAct.kt 的那几个能力 ──

    /** 把中转给的数值取成 Int，超出 Int 范围返回 null。 */
    override fun toIntOrNull(v: Any?): Int? {
        val d = (v as? Number)?.toDouble() ?: return null
        if (d.isNaN() || d > Int.MAX_VALUE || d < Int.MIN_VALUE) return null
        return (v as Number).toInt()
    }

    override fun readTree(): String = readUiTreeText()

    override fun readTreeWithFingerprint(): Pair<String, String?> = readUiTreeTextWithFingerprint()

    override fun fingerprint(): String? = uiTreeFingerprint()

    override fun a11yUnavailable(): String? = a11yUnavailableOrNull()

    override suspend fun runAction(action: AnzhiAction): String = runActionInternal(action)

    override fun requestAction(task: String, uiTree: String): JSONObject? =
        requestDsActionFromVps(task, uiTree)

    override fun requestBatch(task: String, uiTree: String, maxSteps: Int): JSONObject? =
        requestDsActionBatch(task, uiTree, maxSteps)

    override fun screenJson(): JSONObject = screenJsonInternal()

}
