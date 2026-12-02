package com.anzhi.os.cdp

/* ---- ds_act / ds_act_batch：单步与批量执行（自 DsExecutor） ---- */

import android.content.Context
import android.util.Log
import com.anzhi.os.AnzhiAccessibility
import com.anzhi.os.action.AnzhiAction
import com.anzhi.os.cdp.DsExecutor.Companion.DS_ALLOWED_TYPES
import com.anzhi.os.cdp.DsExecutor.Companion.Fallback
import com.anzhi.os.cdp.DsExecutor.Companion.TapEffect
import com.anzhi.os.cdp.DsExecutor.Companion.decideFallback
import com.anzhi.os.cdp.DsExecutor.Companion.judgeTapEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * VPS 的 ds 中转共用的那一趟 HTTP。
 *
 * 单步 / 批量 / 序列三个入口的 body 字段各不相同，但「取网关、带令牌、POST
 * /api/ds/act、非 2xx 记一条就返回 null」这段一模一样，收在这里。
 *
 * 客户端只此一份：超时按 ds 中转的既定约定（单次 20 秒、整通 40 秒），
 * 别再另起一个裸 OkHttpClient —— 那会悄悄变成两个不同的超时行为。
 */
internal object DsTransport {

    private const val TIMEOUT_SEC = 20L

    private val client by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(TIMEOUT_SEC * 2, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    /**
     * @param tag 日志前缀（ds_act / ds_act_batch / ds_sequence）
     * @param build 往 body 里填业务字段的 lambda
     * @return 解析后的 JSON；网关没配、HTTP 非 2xx、解析失败一律 null
     */
    fun post(
        context: Context,
        tag: String,
        build: (JSONObject) -> Unit,
    ): JSONObject? {
        val base = com.anzhi.os.VpsConfig.apiUrl(context).trim().trimEnd('/')
        val token = com.anzhi.os.VpsConfig.apiToken(context).trim()
        if (base.isEmpty() || token.isEmpty()) {
            Log.w(tag, "网关未配置（url/token 有空）⇒ 跳过中转")
            return null
        }
        return try {
            val body = JSONObject().apply(build)
            val req = Request.Builder()
                .url("$base/api/ds/act")
                .addHeader("X-Anzhi-Token", token)
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.w(tag, "HTTP ${resp.code} ⇒ ${text.take(200)}")
                    return null
                }
                JSONObject(text)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(tag, "请求异常 ⇒ ${e.message}")
            null
        }
    }
}

private const val TAG = "DsExecutor"

/** 异常压成一句短的，日志里够认就行。 */
private fun briefErr(e: Throwable): String {
    val t = e.javaClass.simpleName.ifBlank { "throwable" }
    val m = e.message?.trim().orEmpty()
    return if (m.isEmpty()) t else "$t: ${m.take(120)}"
}

/** 无障碍没开时回给模型的那句。 */
private const val A11Y_DOWN =
    "ERROR: 无障碍服务没开（或刚被系统杀掉）⇒ 读树和注入都用不了。" +
        "请让 Cami 到「设置 → 无障碍 → 安知」打开，再重试"

/** 点击后等界面稳定多久再判有没有生效。 */
private const val TAP_SETTLE_MS = 450L

/** 同一次点击最多试几遍（第 2 遍只在前一遍确认没生效时发）。 */
private const val TAP_VERIFY_MAX_ATTEMPTS = 2

/** ds_act_batch 一次最多几步。 */
private const val DS_BATCH_MAX_STEPS = 3

/** 批量里每步之间歇多久。 */
internal const val DS_BATCH_SETTLE_MS = 250L

/** 批量里两步之间的最小间隔，别把注入器堵死。 */
private const val DS_BATCH_STEP_GAP_MS = 120L

/**
 * ds 工具执行时要从宿主 [DsExecutor] 借的那几样。
 *
 * 这几个都是宿主的私有件（读树、注入、跑动作、打中转），搬不出来；
 * 收成一个接口，让 [DsActRunner] 只依赖能力、不依赖整个 executor。
 */
internal interface DsToolHost {
    /** 读当前界面树（失败时返回以 `ERROR:` 开头的串）。 */
    fun readTree(): String

    /** 读树 + 指纹，指纹为 null 表示这次读不出来。 */
    fun readTreeWithFingerprint(): Pair<String, String?>

    /** 界面指纹；读不到时 null。 */
    fun fingerprint(): String?

    /** 无障碍没开时返回一句能直接回给模型的错误，开着返回 null。 */
    fun a11yUnavailable(): String?

    /** 真跑一个动作。 */
    suspend fun runAction(action: AnzhiAction): String

    /** 把中转给的 params 值归一成 Kotlin 基本类型。 */
    fun normalizeValue(value: Any?): Any?

    /** 中转给的数可能超出 Int 范围，越界返回 null。 */
    fun toIntOrNull(value: Any?): Int?

    /** 单步中转。 */
    fun requestAction(task: String, uiTree: String): JSONObject?

    /** 批量中转。 */
    fun requestBatch(task: String, uiTree: String, maxSteps: Int): JSONObject?

    /** 屏幕尺寸（中转据此把归一坐标换回像素）。 */
    fun screenJson(): JSONObject

    /** 中转要用它取网关地址和令牌。 */
    val context: android.content.Context
}

/**
 * ds_act / ds_act_batch 的落地执行。
 *
 * 两个入口共用"读树 → 问中转 → 注入 → 回读确认"这条链，差别只在单步还是多步。
 */
internal class DsActRunner(private val host: DsToolHost) {

    /** 点击 + 生效确认 + 没生效就重试。 */
    suspend fun tapWithVerify(normX: Int, normY: Int): String {
        var lastResult = ""
        var attempt = 0
        var effect = TapEffect.Unknown

        var carriedFp: String? = null
        while (attempt < TAP_VERIFY_MAX_ATTEMPTS) {
            attempt++

            val fpBefore = carriedFp ?: host.fingerprint()
            carriedFp = null
            lastResult = host.runAction(AnzhiAction.Tap(x = normX, y = normY))

            if (lastResult.startsWith("FAILED")) {
                return lastResult + "（点击注入失败，不重试 —— 同一个坐标再发一次也一样）"
            }
            if (fpBefore == null) {
                return lastResult + "（点前读不到界面，无法确认是否生效；不重试）"
            }
            delay(TAP_SETTLE_MS)
            val fpAfter = host.fingerprint()

            effect = judgeTapEffect(fpBefore, fpAfter)
            when (effect) {
                TapEffect.Changed -> return lastResult + "（界面已变化，生效 ✓）"
                TapEffect.Unknown -> return lastResult + "（点完读不到界面，无法确认；不重试）"
                TapEffect.Unchanged -> {
                    if (attempt >= TAP_VERIFY_MAX_ATTEMPTS) break

                    delay(TAP_SETTLE_MS)
                    val fpHold = host.fingerprint()
                    if (judgeTapEffect(fpBefore, fpHold) == TapEffect.Changed) {
                        return lastResult + "（界面已变化，生效 ✓ —— 只是慢了一点）"
                    }

                    carriedFp = fpHold
                    Log.i(TAG, "ds_act 点击未生效（第 $attempt 次），重试同一坐标")
                }
            }
        }
        return lastResult +
            "（界面无变化：已重试到上限 $TAP_VERIFY_MAX_ATTEMPTS 次仍未生效 —— " +
            "可能是元素被挡/禁用/坐标偏了，建议 get_ui_tree 看一眼再决定）"
    }

    /** ds_act：按名字定位，本地命中就直接点，否则问中转。 */
    suspend fun executeAct(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val task = args.optString("task", "").trim()
        if (task.isBlank()) return "ERROR: ds_act 缺少 task"

        val byName = args.optString("by_name", "").trim().ifBlank { task }
        val a11y = AnzhiAccessibility.instance ?: return A11Y_DOWN

        val located = try {
            a11y.locateForDsDetailed(byName)
        } catch (e: Exception) {
            Log.w(TAG, "ds_act 本地定位异常: ${e.message}")
            null
        }
        if (located?.status == com.anzhi.os.DsLocateStatus.HIT && located.location != null) {
            val hit = located.location

            val res = tapWithVerify(hit.normX, hit.normY)
            return "ok: 本地按名命中「$byName」（${hit.className} norm=[${hit.normX},${hit.normY}]）⇒ $res"
        }
        if (located?.status == com.anzhi.os.DsLocateStatus.AMBIGUOUS) {

            val n = located.candidateCount
            if (n < 0) {
                Log.w(TAG, "ds_act：本地数不清「$byName」有几个，不猜，交给中转")
            } else {
                Log.i(TAG, "ds_act：本地「$byName」命中 $n 个，不猜，交给中转")
            }
        }

        val locateName = located?.status?.name ?: "MISS"

        val tree = host.readTree()
        if (tree.startsWith("ERROR:")) return tree

        val gate = decideFallback(
            locateStatus = locateName,
            tree = tree,
            remoteError = null,
        )
        if (gate == Fallback.UseScreenshot) {
            return "ERROR: 这个界面读不到任何节点（自绘控件/游戏/WebView/锁屏）⇒ " +
                "树这条路没用，请改用 screenshot 看一眼，再决定要不要 action{tap,x,y}"
        }

        val remote = host.requestAction(task, tree)

        if (remote == null || !remote.optBoolean("ok", false)) {
            val why = remote?.optString("reason", "")?.trim().orEmpty()
            val err = remote?.optString("error", "")?.trim().orEmpty()

            val fb = decideFallback(
                locateStatus = locateName,
                tree = tree,
                remoteError = err.ifBlank { "transport" },
            )
            return when (fb) {
                Fallback.ScreenshotForOpaque ->
                    "ERROR: 树里没找到「$task」，但界面有 opaque 区域（自绘/网页/视频）" +
                        "（${why.ifBlank { "模型没说理由" }}）⇒ 要找的东西可能在那块里，" +
                        "请改用 screenshot 看一眼"

                Fallback.ReportAbsent ->
                    "ERROR: 界面上确实没有可点的目标（${why.ifBlank { "模型没说理由" }}）" +
                        "⇒ 树是完整可读的，没有 opaque 区域，所以不是读不到 —— " +
                        "别原样重试，先确认这个界面对不对（可能要先打开某个 app/页面）"

                Fallback.UseScreenshot ->
                    "ERROR: 这个界面读不到任何节点 ⇒ 树这条路没用，请改用 screenshot"

                Fallback.TransportError -> {
                    if (err.startsWith("unsafe action")) {
                        "ERROR: 中转给了一个序列模式不允许的动作（$err）⇒ " +
                            "这不是网络问题，是手机侧白名单和中转对不上，属于代码 bug。" +
                            "请改用 get_ui_tree + action{tap,x,y}"
                    } else {
                        val detail = (err.ifBlank { why }).ifBlank { "未配置网关或请求失败" }
                        "ERROR: VPS 中转不可用（$detail）⇒ 请改用 get_ui_tree + action{tap,x,y}"
                    }
                }

                Fallback.AskVps, Fallback.TapLocal ->
                    "ERROR: 中转失败但分流判成「${fb.name}」（不该发生，属于代码 bug）⇒ " +
                        "请改用 get_ui_tree + action{tap,x,y}"
            }
        }

        val actionType = remote.optString("action_type", "").trim()
        if (actionType.isEmpty()) {
            return "ERROR: VPS 中转没给出 action_type ⇒ 请改用 get_ui_tree + action{tap,x,y}"
        }
        // 中转模型只能点，不能输入：输入类由主模型自己发 action{type_text}
        if (actionType !in DS_ALLOWED_TYPES) {
            return "ERROR: ds_act 只允许 ${DS_ALLOWED_TYPES.joinToString("/")}，" +
                "不支持「$actionType」⇒ 要输入内容请改用 action{action_type:\"type_text\"} 自己发"
        }

        val merged = LinkedHashMap<String, Any?>()
        merged["action_type"] = actionType
        remote.optJSONObject("params")?.let { p ->
            p.keys().forEach { k -> merged[k] = host.normalizeValue(p.opt(k)) }
        }
        val reason = remote.optString("reason", "").trim()

        val tapX = host.toIntOrNull(merged["x"])
        val tapY = host.toIntOrNull(merged["y"])
        val body: String = if (actionType == "tap" && merged["x"] is Number && merged["y"] is Number) {
            if (tapX == null || tapY == null) {
                "ERROR: 中转给的 tap 坐标超出 Int 范围（x=${merged["x"]}, y=${merged["y"]}）"
            } else {
                tapWithVerify(tapX, tapY)
            }
        } else {
            val fpBefore = host.fingerprint()
            host.runAction(AnzhiAction.fromMap(merged)) + verifyAfterAction(fpBefore)
        }
        return if (reason.isEmpty()) body else "$body（ds 判断：$reason）"
    }

    /** 动作执行完，回读界面确认真的发生了什么。 */
    private suspend fun verifyAfterAction(fpBefore: String?): String {
        if (fpBefore == null) return ""
        delay(DS_BATCH_SETTLE_MS)

        val fpAfter = host.fingerprint()
        return when (judgeTapEffect(fpBefore, fpAfter)) {
            TapEffect.Unchanged ->
                "（界面没有任何变化 —— 可能没生效：点空了、按钮是禁用的、或这个操作本来就不改界面）"

            TapEffect.Changed -> "（界面已变化）"
            TapEffect.Unknown -> "（执行后读不到界面，无法确认是否生效）"
        }
    }

    /** ds_act_batch：一次往返执行 1~3 个连续动作。 */
    suspend fun executeBatch(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val task = args.optString("task", "").trim()
        if (task.isBlank()) return "ERROR: ds_act_batch 缺少 task"
        val maxSteps = args.optInt("max_steps", DS_BATCH_MAX_STEPS)
            .coerceIn(1, DS_BATCH_MAX_STEPS)

        host.a11yUnavailable()?.let { return it }

        val (tree, firstFp) = host.readTreeWithFingerprint()
        if (tree.startsWith("ERROR:")) return tree

        if (firstFp == null) {
            return "ERROR: 读不到界面指纹（树是空的或读失败）⇒ 批量无法逐步确认效果，" +
                "一步都不执行。请改用 ds_act 单步做，或先 screenshot 看一眼"
        }

        val remote = host.requestBatch(task, tree, maxSteps)

        if (remote == null || !remote.optBoolean("ok", false)) {
            val why = remote?.optString("reason", "")?.trim().orEmpty()
            val err = remote?.optString("error", "")?.trim().orEmpty()
            val fb = decideFallback(
                locateStatus = "MISS",   
                tree = tree,
                remoteError = err.ifBlank { "transport" },
            )
            return when (fb) {
                Fallback.ScreenshotForOpaque ->
                    "ERROR: 树里没找到可做的操作，但界面有 opaque 区域（自绘/网页/视频）" +
                        "（${why.ifBlank { "模型没说理由" }}）⇒ 请改用 screenshot 看一眼"
                Fallback.ReportAbsent ->
                    "ERROR: 界面上没有可点的目标（${why.ifBlank { "模型没说理由" }}）" +
                        "⇒ 树是完整可读的，不是读不到 —— 别原样重试，" +
                        "先确认这个界面对不对，或用 get_ui_tree 看一眼"
                Fallback.UseScreenshot ->
                    "ERROR: 这个界面读不到任何节点 ⇒ 树这条路没用，请改用 screenshot"
                Fallback.TransportError -> {

                    val detail = (err.ifBlank { why }).ifBlank { "未配置网关或请求失败" }
                    if (err.startsWith("unsafe action")) {
                        "ERROR: 中转给了一个不允许的动作（$err）⇒ 不是网络问题，" +
                            "是手机侧白名单和中转对不上（代码 bug）⇒ " +
                            "请改用 get_ui_tree + action{tap,x,y}"
                    } else {
                        "ERROR: VPS 中转不可用（$detail）⇒ 请改用 get_ui_tree + action{tap,x,y}"
                    }
                }

                Fallback.AskVps, Fallback.TapLocal ->
                    "ERROR: 批量分流判成「${fb.name}」（不该发生，属于代码 bug）" +
                        "⇒ 请改用 get_ui_tree + action{tap,x,y}"
            }
        }

        val stepsOrNull = remote.optJSONArray("steps")
        if (stepsOrNull == null || stepsOrNull.length() == 0) {

            val why = remote.optString("reason", "").trim()
            return if (stepsOrNull == null) {
                "ERROR: VPS 回包里没有 steps 字段（协议不对，别原样重试）⇒ " +
                    "请改用 get_ui_tree + action{tap,x,y}"
            } else {
                "ERROR: 界面上没有可点的目标（${why.ifBlank { "模型没说理由" }}）⇒ " +
                    "别原样重试，先用 get_ui_tree 看一眼真实界面"
            }
        }
        val steps: org.json.JSONArray = stepsOrNull   

        val done = ArrayList<String>()
        var executed = 0

        var lastFp: String? = firstFp
        for (i in 0 until steps.length()) {

            if (executed >= maxSteps) {
                done.add("（还剩 ${steps.length() - i} 步未执行：已达 max_steps 上限 ${maxSteps}）")
                break
            }
            val step = steps.optJSONObject(i)
                ?: return sequenceSummary(done, "ERROR: 第 ${i + 1} 步格式不对")

            val type = step.optString("action_type", "").trim()

            if (type.isEmpty()) {
                return sequenceSummary(
                    done,
                    "ERROR: 第 ${i + 1} 步没有 action_type（协议不对，不是白名单问题）⇒ " +
                        "请改用 ds_act 逐条做"
                )
            }

            if (type !in DS_ALLOWED_TYPES) {
                return sequenceSummary(
                    done,
                    "ERROR: 第 ${i + 1} 步是「$type」—— 批量只允许 ${DS_ALLOWED_TYPES.joinToString("/")}，" +
                        "输入/提交类动作必须单步确认 ⇒ 请改用 ds_act 逐条做"
                )
            }

            val merged = LinkedHashMap<String, Any?>()
            merged["action_type"] = type
            step.optJSONObject("params")?.let { p ->
                p.keys().forEach { k -> merged[k] = host.normalizeValue(p.opt(k)) }
            }
            val result = try {
                host.runAction(AnzhiAction.fromMap(merged))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "FAILED: ${briefErr(e)}"
            }
            done.add("$type → $result")
            executed++

            if (result.startsWith("FAILED")) {
                return sequenceSummary(done, "第 ${i + 1} 步失败，后续 ${steps.length() - i - 1} 步已放弃")
            }

            if (i < steps.length() - 1) delay(DS_BATCH_STEP_GAP_MS)

            if (i < steps.length() - 1) {

                if (type == "back" || type == "home") {

                    delay(DS_BATCH_SETTLE_MS)
                    val afterFp = host.fingerprint()
                    if (afterFp != null) lastFp = afterFp
                } else {
                    delay(DS_BATCH_SETTLE_MS)
                    val nowFp = host.fingerprint()

                    when (judgeTapEffect(lastFp, nowFp)) {
                        TapEffect.Unknown -> return sequenceSummary(
                            done,
                            "第 ${i + 1} 步之后读不到界面的树，无法确认效果 ⇒ 后续 " +
                                "${steps.length() - i - 1} 步已放弃（不知道界面在哪就别继续点）"
                        )
                        TapEffect.Unchanged -> return sequenceSummary(
                            done,
                            "第 ${i + 1} 步执行完界面**没有任何变化** ⇒ 这一步多半没生效，" +
                                "后续 ${steps.length() - i - 1} 步是按旧界面算的坐标，已放弃。" +
                                "请用 get_ui_tree 看一眼真实界面再决定"
                        )
                        TapEffect.Changed -> lastFp = nowFp
                    }
                }
            }
        }
        val reason = remote.optString("reason", "").trim()
        val body = sequenceSummary(done, null)
        return if (reason.isEmpty()) body else "$body（ds 判断：$reason）"
    }
}
