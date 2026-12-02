package com.anzhi.os.cdp

/* ---- ds_sequence：跨界面多步流程与收尾文案（自 DsExecutor） ---- */

import android.util.Log
import com.anzhi.os.action.AnzhiAction
import com.anzhi.os.cdp.DsExecutor.Companion.DS_ALLOWED_TYPES
import com.anzhi.os.cdp.DsExecutor.Companion.Fallback
import com.anzhi.os.cdp.DsExecutor.Companion.TapEffect
import com.anzhi.os.cdp.DsExecutor.Companion.decideFallback
import com.anzhi.os.cdp.DsExecutor.Companion.judgeTapEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * 把跑完的步骤拼成一段回执。
 *
 * 以「（」开头的是过程备注（不是真的一步），后面接 `· `；真正执行的步骤编号成 1./2./3.。
 * 纯字符串处理，不碰界面和网络，所以单独放在这里。
 *
 * @param done 每一步的正文，顺序即执行顺序
 * @param interrupted 中途被打断的原因，没被打断传 null
 * @param terminal 模型给了终结语时用它替代默认的「ok: 执行 N 步」
 */
internal fun sequenceSummary(
    done: List<String>,
    interrupted: String?,
    terminal: String? = null,
): String {
    val real = done.filterNot { it.startsWith("（") }

    if (real.isEmpty()) {
        return when {
            terminal != null -> terminal
            interrupted != null -> interrupted
            else -> "ok: 一步都没执行（模型认为当前界面已经是目标状态）"
        }
    }
    val head = terminal ?: "ok: 执行 ${real.size} 步"
    val sb = StringBuilder(head)
    var n = 0
    for (s in done) {
        if (s.startsWith("（")) {
            sb.append("\n  · $s")
        } else {
            n++
            sb.append("\n  $n. $s")
        }
    }
    if (terminal == null && interrupted != null) sb.append("\n⚠️ $interrupted")
    return sb.toString()
}

private const val TAG = "DsExecutor"

/** 异常压成一句短的，日志里够认就行。 */
private fun briefErr(e: Throwable): String {
    val t = e.javaClass.simpleName.ifBlank { "throwable" }
    val m = e.message?.trim().orEmpty()
    return if (m.isEmpty()) t else "$t: ${m.take(120)}"
}

/** 一条序列最多几步。 */
private const val DS_SEQUENCE_MAX_STEPS = 8

/** 整条序列最长跑多久（毫秒）。 */
private const val DS_SEQUENCE_MAX_TOTAL_MS = 180_000L

/** 连续几步都判定"界面没动"就停手 —— 再打下去只是瞎点。 */
private const val DS_SEQUENCE_STUCK_LIMIT = 2

/** get_ui_tree 回传上限（字符）。 */
private const val MAX_UI_TREE_CHARS = 60_000

/**
 * ds_sequence：一条指令跑完整条跨界面流程。
 *
 * 和 ds_act_batch 的区别是它不问"下一步做什么"，一次就把整条路线领回来，
 * 所以每步之间要自己确认界面有没有动 —— 不然一串动作全打在同一屏上。
 */
internal class DsSequenceRunner(private val host: DsToolHost) {

    /** ds_sequence：一条指令跑完整条**跨界面**流程，中间不回安知。 */
    suspend fun executeSequence(toolCall: ToolCall): String {
        val args = JSONObject(if (toolCall.args.isBlank()) "{}" else toolCall.args)
        val task = args.optString("task", "").trim()
        if (task.isBlank()) return "ERROR: ds_sequence 缺少 task"
        val maxSteps = args.optInt("max_steps", DS_SEQUENCE_MAX_STEPS)
            .coerceIn(1, DS_SEQUENCE_MAX_STEPS)

        host.a11yUnavailable()?.let { return it }

        val done = ArrayList<String>()
        var executed = 0
        var stuck = 0
        var lastReason = ""

        val startedAt = android.os.SystemClock.elapsedRealtime()

        while (executed < maxSteps) {

            val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
            if (elapsed > DS_SEQUENCE_MAX_TOTAL_MS) {
                return sequenceSummary(
                    done,
                    null,
                    terminal = "⚠️ 已跑 ${elapsed / 1000} 秒（总时长上限 " +
                        "${DS_SEQUENCE_MAX_TOTAL_MS / 1000} 秒），做完 $executed 步就停了。" +
                        "不一定是走错，可能是中转在拖 —— 任务没完就再调一次 ds_sequence 接着说",
                )
            }

            val (tree, fpBefore) = host.readTreeWithFingerprint()
            if (tree.startsWith("ERROR:")) {
                return sequenceSummary(done, "读不到界面 ⇒ 停（${tree.removePrefix("ERROR: ")}）")
            }

            if (fpBefore == null) {
                return sequenceSummary(
                    done,
                    "第 ${executed + 1} 步前读不到界面指纹（树是空的或读失败）⇒ 停下。" +
                        "这时无法判断动作有没有生效，继续做只是空转 —— " +
                        "请改用 ds_act 单步做，或先 screenshot 看一眼"
                )
            }

            val remote = requestStep(task, tree, executed, maxSteps)
            if (remote == null || !remote.optBoolean("ok", false)) {
                val why = remote?.optString("reason", "")?.trim().orEmpty()
                val err = remote?.optString("error", "")?.trim().orEmpty()

                val fb = decideFallback(
                    locateStatus = "MISS",
                    tree = tree,
                    remoteError = err.ifBlank { "transport" },
                )
                return when (fb) {
                    Fallback.ScreenshotForOpaque -> sequenceSummary(
                        done,
                        "这一屏找不到往前走的东西，但界面有 opaque 区域（自绘/网页/视频）" +
                            "（${why.ifBlank { "没说理由" }}）⇒ 停，改用 screenshot 看一眼"
                    )
                    Fallback.ReportAbsent -> sequenceSummary(
                        done,
                        "模型说这一屏没法往前走（${why.ifBlank { "没说理由" }}）⇒ 停，" +
                            "可能走岔了或目标不在这个 app 里。树是完整可读的，不是读不到"
                    )
                    Fallback.UseScreenshot -> sequenceSummary(
                        done, "这一屏读不到任何节点 ⇒ 停，改用 screenshot"
                    )
                    Fallback.TransportError -> {

                        val detail = (err.ifBlank { why }).ifBlank { "未配置网关或请求失败" }
                        if (err.startsWith("unsafe action")) {
                            sequenceSummary(
                                done,
                                "中转给了一个序列模式不允许的动作（$err）⇒ 不是网络问题，" +
                                    "是手机侧白名单和中转对不上（代码 bug）⇒ 停"
                            )
                        } else {
                            sequenceSummary(done, "VPS 中转不可用（$detail）⇒ 停")
                        }
                    }

                    Fallback.AskVps, Fallback.TapLocal -> sequenceSummary(
                        done, "序列分流判成「${fb.name}」（不该发生，属于代码 bug）⇒ 停"
                    )
                }
            }

            if (remote.optBoolean("done", false)) {
                lastReason = remote.optString("reason", "").trim()
                return sequenceSummary(
                    done,
                    null,
                    terminal = "ok: 任务已完成" + if (lastReason.isEmpty()) "" else "（$lastReason）"
                )
            }

            val type = remote.optString("action_type", "").trim()

            if (type.isEmpty()) {
                return sequenceSummary(
                    done,
                    "第 ${executed + 1} 步：中转回了 ok 但没给 action_type（协议对不上，不是白名单问题）⇒ 停"
                )
            }
            if (type !in DS_ALLOWED_TYPES) {
                return sequenceSummary(
                    done,
                    "第 ${executed + 1} 步是「$type」—— 序列只允许 " +
                        "${DS_ALLOWED_TYPES.joinToString("/")}，输入/提交类必须单步确认"
                )
            }

            val merged = LinkedHashMap<String, Any?>()
            merged["action_type"] = type
            remote.optJSONObject("params")?.let { p ->
                p.keys().forEach { k -> merged[k] = host.normalizeValue(p.opt(k)) }
            }
            val result = try {
                host.runAction(AnzhiAction.fromMap(merged))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "FAILED: ${briefErr(e)}"
            }
            executed++
            done.add("$type → $result")
            if (result.startsWith("FAILED")) {
                return sequenceSummary(done, "第 $executed 步注入失败 ⇒ 停")
            }

            if (type != "back" && type != "home") {   
                delay(DS_BATCH_SETTLE_MS)
                val fpAfter = host.fingerprint()

                when (judgeTapEffect(fpBefore, fpAfter)) {
                    TapEffect.Unchanged -> {
                        stuck++
                        done.add("（第 $executed 步后界面无变化，连续 $stuck 次）")
                        if (stuck >= DS_SEQUENCE_STUCK_LIMIT) {
                            return sequenceSummary(
                                done,
                                "连续 $stuck 步界面没有任何变化 ⇒ 这条路走不通了，停。" +
                                    "请看一眼真实界面（get_ui_tree）确认卡在哪"
                            )
                        }
                    }
                    TapEffect.Changed -> stuck = 0

                    TapEffect.Unknown -> Unit
                }
            } else {

                delay(DS_BATCH_SETTLE_MS)
            }
        }

        return sequenceSummary(
            done,
            null,
            terminal = "⚠️ 已做完 $executed 步但还没到终点（达 max_steps=$maxSteps 上限）。" +
                "任务如果还没完成，再调一次 ds_sequence 接着说",
        )
    }

    /** 问 VPS：**基于这一屏**，下一步该做什么。 */
    fun requestStep(
        task: String,
        uiTree: String,
        doneSteps: Int,
        maxSteps: Int,
    ): JSONObject? = DsTransport.post(host.context, "ds_sequence") { body ->
        body.put("task", task)
        body.put("ui_tree", uiTree.take(MAX_UI_TREE_CHARS))
        body.put("sequence", true)
        body.put("step_index", doneSteps)
        body.put("max_steps", maxSteps)
        body.put("screen", host.screenJson())
    }?.also { json ->
        if (!json.optBoolean("ok", false)) {
            Log.w(TAG, "ds_sequence: 中转返回 ok=false ⇒ ${json.optString("error").take(200)}")
        }
    }
}
