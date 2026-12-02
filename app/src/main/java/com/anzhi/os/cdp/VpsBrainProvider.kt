package com.anzhi.os.cdp

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/** 实现 A（M1 大脑）：直连 VPS API。 */
class VpsBrainProvider(
    /** 两个值都是**每次请求现读**，不在构造时冻结。 */
    private val baseUrl: () -> String,
    private val apiToken: () -> String,
    /** M2：手机 DS 执行器（可空，保持向后兼容）。 */
    private val executor: DsExecutor? = null,
    /** 用来取当前活动网络把出站 socket 绑上去；为 null 时退回未绑定路径。 */
    private val appContext: Context? = null
) : AnzhiBrainProvider {

    companion object {
        private const val TAG = "VpsBrainProvider"
        /** 手机工具续轮循环上限，防死循环。 */
        private const val MAX_TOOL_ROUNDS = 30

        /** 整轮对话的总时长预算，单位是"几个 `timeoutSeconds`"。 */
        private const val TOTAL_BUDGET_ROUNDS = 4

        /** 1=把 HTTP 绑到活动网络（默认），0=走老的未绑定路径。 */
        private const val NET_BIND_KEY = "anzhi_net_bind"
        private const val NET_BIND_DEFAULT = 1

        /** 历史里 tool 结果单个字符上限：截图 b64 可达 2.4MB，留在历史里每轮都要重发。 */
        private const val MAX_TOOL_RESULT_CHARS = 8_000

        /** 历史总字符预算，超了从最老的成对消息开始丢。 */
        private const val MAX_HISTORY_CHARS = 120_000
    }

    override val name: String = "VPS 直连大脑"
    override val isPrimary: Boolean = true

    /** 进程级累积对话历史（含 tool 消息），VpsBrainProvider 实例存活期内持续累积 */
    private val messageHistory = mutableListOf<Map<String, Any>>()
    /** messageHistory 的锁：chat 跑在 IO 线程，旧会话未收线时新会话可能并发进来 */
    private val historyLock = Any()

    override fun isAvailable(): Boolean = baseUrl().isNotBlank() && apiToken().isNotBlank()

    override suspend fun chat(
        snapshot: ConversationSnapshot,
        userMessage: String,
        timeoutSeconds: Int
    ): BrainChatResult? = withContext(Dispatchers.IO) {
        if (!isAvailable()) {
            Log.w(TAG, "VPS 直连不可用（api_url 或 token 为空）")
            return@withContext null
        }

        try {

            var messages: List<Map<String, Any>> = synchronized(historyLock) {
                messageHistory.toMutableList() + listOf(mapOf("role" to "user", "content" to userMessage))
            }
            val phoneSnapshot = snapshot.toInjectJson()

            val deadlineMs = android.os.SystemClock.elapsedRealtime() +
                (timeoutSeconds * 1000L * TOTAL_BUDGET_ROUNDS)

            for (round in 0 until MAX_TOOL_ROUNDS) {

                if (!isActive) {
                    Log.i(TAG, "续轮循环中止：协程已取消（round=$round）")
                    return@withContext null
                }
                if (android.os.SystemClock.elapsedRealtime() > deadlineMs) {
                    Log.w(TAG, "续轮循环中止：整轮对话预算用尽" +
                        "（round=$round/${MAX_TOOL_ROUNDS}，预算=${timeoutSeconds * TOTAL_BUDGET_ROUNDS}s）")
                    return@withContext BrainChatResult("（工具循环超时，这一轮先到这里）", emptyList())
                }
                val response = postProxyChat(messages, phoneSnapshot, timeoutSeconds)
                    ?: return@withContext null

                val content: String? = if (response.has("content") && !response.isNull("content")) {
                    response.optString("content")
                } else null
                if (content != null) {
                    synchronized(historyLock) {
                        messageHistory.clear()
                        messageHistory.addAll(messages)
                        messageHistory.add(mapOf("role" to "assistant", "content" to content))
                        trimHistory(messageHistory)
                    }
                    Log.d(TAG, "VPS 直连回复成功 (${content.length} chars, round=$round)")
                    return@withContext BrainChatResult(text = content, toolCalls = emptyList())
                }

                val toolCallsArray = response.optJSONArray("tool_calls")
                if (toolCallsArray != null && toolCallsArray.length() > 0) {
                    val dsExecutor = this@VpsBrainProvider.executor
                    if (dsExecutor == null) {
                        Log.w(TAG, "收到手机工具调用但 DS 执行器未接线（M2 未启用）")
                        return@withContext BrainChatResult("（工具执行器未接线）", emptyList())
                    }

                    val toolCalls = (0 until toolCallsArray.length()).mapNotNull { i ->

                        val tc = toolCallsArray.optJSONObject(i) ?: return@mapNotNull null
                        ToolCall(
                            id = tc.optString("id", ""),
                            name = tc.optString("name", ""),
                            args = tc.optString("args", "{}")
                        )
                    }
                    Log.d(TAG, "收到 ${toolCalls.size} 个手机工具调用, round=$round")

                    val toolResultMessages = toolCalls.map { tc ->
                        val resultText = clipToolResult(dsExecutor.execute(tc))
                        mapOf(
                            "role" to "tool",
                            "tool_call_id" to tc.id,
                            "content" to resultText
                        )
                    }

                    val pending = response.optJSONArray("pending_messages")
                    val pendingList = if (pending != null && pending.length() > 0) {
                        pendingMessagesToList(pending)
                    } else emptyList()

                    // listen 刚录的那段：挂成一条带 audio 的 user 消息，
                    // 网关 llm_wire 会把它翻成 input_audio / inlineData 送到模型眼前。
                    val audioMsg = com.anzhi.os.hardware.AnzhiPendingAudio.take()?.let { (url, sec) ->
                        listOf(
                            mapOf(
                                "role" to "user",
                                "content" to "（这是你刚录的 ${sec} 秒，自己听）",
                                "audio" to listOf(url),
                            )
                        )
                    } ?: emptyList()

                    messages = pendingList + toolResultMessages + audioMsg
                    continue
                }

                Log.w(TAG, "VPS /proxy_chat 响应缺少 content 与 tool_calls（round=$round）")
                return@withContext null
            }

            Log.w(TAG, "VPS 工具续轮循环达到上限($MAX_TOOL_ROUNDS)，终止")
            BrainChatResult("（工具循环超限）", emptyList())
        } catch (e: kotlinx.coroutines.CancellationException) {

            throw e
        } catch (e: Exception) {
            Log.e(TAG, "VPS 直连 chat 调用失败: ${e.message}")
            null
        }
    }

    /** tool 结果超长就截断：截图 b64 最大 2.4MB，原样留在历史里每轮都要重发。 */
    private fun clipToolResult(text: String): String {
        if (text.length <= MAX_TOOL_RESULT_CHARS) return text
        Log.i(TAG, "tool 结果截断: ${text.length} → $MAX_TOOL_RESULT_CHARS 字符")
        return text.take(MAX_TOOL_RESULT_CHARS) +
            "\n…（结果被截断，原长 ${text.length} 字符；要看完整内容请重新执行并缩小范围）"
    }

    /** 历史超预算就从最老的开始丢，避免常驻进程无限增长。 */
    private fun trimHistory(list: MutableList<Map<String, Any>>) {
        var total = 0
        for (m in list) total += (m["content"] as? String)?.length ?: 0

        var dropped = 0
        while (total > MAX_HISTORY_CHARS && list.isNotEmpty()) {
            val removed = list.removeAt(0)
            total -= (removed["content"] as? String)?.length ?: 0
            dropped++
            // 一次工具调用在协议上是「assistant(tool_calls) + 若干 tool」，一个整体。
            // 只丢掉前半截、留下孤儿 tool 消息，上游会直接报 400（tool_call_id 找不到对应调用）。
            // 所以刚丢的如果是 assistant，就把紧跟其后的 tool 一起丢干净。
            if (removed["role"] == "assistant") {
                while (list.isNotEmpty() && list[0]["role"] == "tool") {
                    val orphan = list.removeAt(0)
                    total -= (orphan["content"] as? String)?.length ?: 0
                    dropped++
                }
            }
        }
        if (dropped > 0) Log.i(TAG, "历史裁剪: 丢掉最老 $dropped 条，剩 ${list.size} 条 / $total 字符")
    }

    /** 把 VPS 返回的 pending_messages（JSONArray）转成可回传的 List<Map>。 */
    private fun pendingMessagesToList(pending: JSONArray): List<Map<String, Any>> {
        val result = mutableListOf<Map<String, Any>>()
        for (i in 0 until pending.length()) {
            val item = pending.opt(i)
            if (item is JSONObject) {
                val m = LinkedHashMap<String, Any>()
                item.keys().forEach { key -> m[key] = item.opt(key) }
                result.add(m)
            } else if (item != null) {

                result.add(mapOf("role" to "user", "content" to item.toString()))
            }
        }
        return result
    }

    override suspend fun wake(
        snapshot: ConversationSnapshot,
        timeoutSeconds: Int
    ): String? = withContext(Dispatchers.IO) {
        if (!isAvailable()) return@withContext null

        try {
            val wakePrompt = "根据当前状态判断你是否需要主动说话，如果需要返回 speak 指令 JSON，否则返回空"
            val messages = listOf(mapOf("role" to "user", "content" to wakePrompt))
            val phoneSnapshot = snapshot.toInjectJson()
            val response = postProxyChat(messages, phoneSnapshot, timeoutSeconds)
                ?: return@withContext null

            val content = if (response.isNull("content")) null else response.optString("content", null)
            content
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "VPS 直连 wake 调用失败: ${e.message}")
            null
        }
    }

    /** README §九 唤醒协议的直连实现（唤醒上下文版）。 */
    suspend fun wakeWithContext(
        wakeContext: JSONObject,
        timeoutSeconds: Int = 90
    ): String? = withContext(Dispatchers.IO) {
        if (!isAvailable()) {
            Log.w(TAG, "唤醒轮次无法发出：api_url 或 token 为空（在设置界面填一次即可）")
            return@withContext null
        }
        try {
            val messages = listOf(
                mapOf("role" to "user", "content" to wakeContext.toString())
            )
            val phoneSnapshot = wakeContext.optJSONObject("context") ?: wakeContext
            val response = postProxyChat(messages, phoneSnapshot, timeoutSeconds)
                ?: return@withContext null
            val content = if (response.isNull("content")) null else response.optString("content", null)
            if (content.isNullOrBlank()) {

                val toolActions = wakeActionsFromToolCalls(response.optJSONArray("tool_calls"))
                if (toolActions.isNotEmpty()) return@withContext toolActions
                val keys = response.keys().asSequence().joinToString(",").ifBlank { "空对象" }
                val tools = response.optJSONArray("tool_calls")
                val toolNote = if (tools != null && tools.length() > 0) {
                    " tool_calls=" + (0 until tools.length())
                        .joinToString(",") { i -> tools.optJSONObject(i)?.optString("name") ?: "?" }
                } else ""
                Log.w(TAG, "唤醒轮次收到空正文：keys=[$keys]$toolNote（正文与 speak 工具调用都没有，本轮不发话）")
                return@withContext null
            }

            val looksLikeProtocol = content.trimStart().startsWith("{") && content.contains("actions")
            if (!looksLikeProtocol) {
                val toolActions = wakeActionsFromToolCalls(response.optJSONArray("tool_calls"))
                if (toolActions.isNotEmpty()) {
                    Log.i(TAG, "wake_action_from_tool：正文是散文不是 actions，但 tool_calls 里有可执行动作 ⇒ 按 actions 走")
                    return@withContext toolActions
                }
            }
            content
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "VPS 直连唤醒调用失败: ${e.message}")
            null
        }
    }

    /**
     * 唤醒轮刚录到的那段音频，补发一轮让她亲耳听。
     *
     * 唤醒轮只发一次请求、不续轮，所以 `listen` 在唤醒里录到的音频不会自己跟过去。
     * 不补这一轮，那段录音就一直在暂存处等到下次聊天 —— 那时她已经不知道自己在听什么了。
     *
     * @return 她听完说的一句话；没有音频 / 发不出去都返回 null
     */
    suspend fun wakeFollowUpWithAudio(timeoutSeconds: Int = 90): String? =
        withContext(Dispatchers.IO) {
            val (url, sec) = com.anzhi.os.hardware.AnzhiPendingAudio.take()
                ?: return@withContext null
            if (!isAvailable()) {
                Log.w(TAG, "录到的音频没发出去：api_url 或 token 为空")
                return@withContext null
            }
            try {
                val messages = listOf(
                    mapOf(
                        "role" to "user",
                        "content" to "（这是你刚录的 ${sec} 秒，自己听）",
                        "audio" to listOf(url),
                    )
                )
                val response = postProxyChat(messages, null, timeoutSeconds)
                    ?: return@withContext null
                val text = if (response.isNull("content")) null
                           else response.optString("content", null)
                Log.i(TAG, "听完那段说了 ${text?.length ?: 0} 字")
                text
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "音频续轮失败: ${e.javaClass.simpleName} ${e.message}")
                null
            }
        }

    /** 把唤醒轮收到的 tool_calls 翻回唤醒协议 §九 的 actions JSON 字符串；没有可执行的就返回空串。 */
    private fun wakeActionsFromToolCalls(tools: JSONArray?): String {
        if (tools == null || tools.length() == 0) return ""
        val actions = JSONArray()
        for (i in 0 until tools.length()) {
            val tc = tools.optJSONObject(i) ?: continue
            val name = tc.optString("name")
            val args = try {
                JSONObject(tc.optString("args").ifBlank { "{}" })
            } catch (e: Exception) {
                JSONObject()
            }
            val action: JSONObject? = when (name) {
                "speak" -> {
                    val text = args.optString("text", "")
                    if (text.isBlank()) {
                        Log.w(TAG, "speak 工具调用没有 text，忽略")
                        null
                    } else {

                        JSONObject().put("type", "speak").put("text", text).also { a ->
                            args.optString("voice", "").takeIf { it.isNotBlank() }?.let { a.put("voice", it) }
                        }
                    }
                }
                "screenshot" -> JSONObject().put("type", "screencap")
                "listen" -> {
                    val a = JSONObject().put("type", "listen")
                    args.optInt("seconds", 0).takeIf { it > 0 }?.let { a.put("seconds", it) }
                    args.optString("conclusion", "").takeIf { it.isNotBlank() }
                        ?.let { a.put("conclusion", it) }
                    a
                }
                "launch_app" -> {
                    val app = args.optString("app_name", "")
                    if (app.isBlank()) null
                    else JSONObject().put("type", "open_app").put("app_name", app)
                }
                "action" -> {
                    val merged = JSONObject()
                    args.keys().forEach { k -> if (k != "params") merged.put(k, args.opt(k)) }
                    args.optJSONObject("params")?.let { p ->
                        p.keys().forEach { k -> merged.put(k, p.opt(k)) }
                    }
                    val t = merged.optString("action_type", "")
                    if (t.isBlank()) null else merged.put("type", t)
                }
                else -> {
                    Log.i(TAG, "唤醒轮收到暂未接线的网关工具「$name」，忽略")
                    null
                }
            }
            action?.let { actions.put(it) }
        }
        if (actions.length() == 0) return ""
        Log.i(TAG, "唤醒轮把 ${actions.length()} 个工具调用翻回 §九 actions")
        return JSONObject()
            .put("actions", actions)
            .put("why", "gateway_tool_call")
            .toString()
    }

    override fun shutdown() {
        Log.i(TAG, "VPS 直连供应者已关闭")
    }

    /** 取当前活动网络，把出站 socket 绑到它的 netId 上。 */
    private fun boundNetworkOrNull(reason: MutableList<String>): android.net.Network? {
        val ctx = appContext ?: run {
            reason.add("无 Context")
            return null
        }
        return try {
            if (Settings.Secure.getInt(ctx.contentResolver, NET_BIND_KEY, NET_BIND_DEFAULT) == 0) {
                reason.add("旋钮 $NET_BIND_KEY=0")
                return null
            }
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: run {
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
            reason.add("netId=${net.netId} transports=${caps.transportTypes.joinToString(",")}")
            net
        } catch (e: Exception) {
            reason.add("取网络异常 ${e.javaClass.simpleName}")
            null
        }
    }

    /** POST ${baseUrl}/proxy_chat。 */
    private fun postProxyChat(
        messages: List<Map<String, Any>>,
        phoneSnapshot: JSONObject?,
        timeoutSeconds: Int
    ): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${baseUrl().trimEnd('/')}/proxy_chat")
            val why = mutableListOf<String>()
            val net = boundNetworkOrNull(why)
            Log.i(TAG, "出站路径：${if (net == null) "未绑定 → ${url.host}" else "绑定网络 → ${url.host}"}（${why.joinToString()}）")
            val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true

                connectTimeout = timeoutSeconds * 1000
                readTimeout = timeoutSeconds * 1000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", apiToken())
            }

            val body = JSONObject().apply {
                put("messages", JSONArray().apply {
                    messages.forEach { m ->
                        put(JSONObject().apply {

                            m.forEach { (k, v) -> put(k, v) }
                        })
                    }
                })
                if (phoneSnapshot != null) {
                    put("phone_snapshot", phoneSnapshot)
                }
            }

            OutputStreamWriter(c.outputStream).use { writer ->
                writer.write(body.toString())
                writer.flush()
            }

            val responseText = if (c.responseCode in 200..299) {

                c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                val errorBody = try {
                    c.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (e: Exception) {

                    Log.w(TAG, "读 VPS 错误响应体失败: ${e.javaClass.simpleName}: ${e.message}")
                    ""
                }
                Log.w(TAG, "VPS /proxy_chat HTTP ${c.responseCode}: ${errorBody.take(300)}")
                return null
            }

            Log.i(TAG, "VPS /proxy_chat 回执 HTTP ${c.responseCode} ${responseText.length}B")

            JSONObject(responseText)
        } catch (e: Exception) {

            Log.e(TAG, "VPS /proxy_chat 调用异常: ${e.message}" +
                    (e.cause?.message?.let { " ← $it" } ?: "") +
                    "  url=${baseUrl().trimEnd('/')}/proxy_chat")
            null
        } finally {
            conn?.disconnect()
        }
    }
}
