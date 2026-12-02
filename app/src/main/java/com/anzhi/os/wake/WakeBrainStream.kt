package com.anzhi.os.wake

/* ---- 脑侧推送：SSE 长连接与帧处理（自 AnzhiWakeManager） ---- */

import android.content.Context
import android.util.Log
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.AnzhiVoiceOut
import com.anzhi.os.VpsConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

private const val TAG = "AnzhiWakeManager"

/** 网关推来的话按"脑侧说"处理，跟用户直接问走不同的语音标记。 */
internal const val BRAIN_SPEAK_VOICE_TAG = "brain"

private const val SSE_PATH = "/events"
private const val SSE_CONNECT_MS = 5_000
private const val SSE_READ_MS = 75_000
private const val SSE_BACKOFF_MIN_MS = 5_000L
private const val SSE_BACKOFF_MAX_MS = 60_000L

private const val KEY_LAST_BRAIN_PUSH_TEXT = "last_brain_push_text"

/**
 * 网关 SSE 长连接。
 *
 * 手机是"网页之外的第二个听众"：网关上有脑侧的话，这条连接就把它取回来念出去。
 * 断开按指数退避重连，上限 [SSE_BACKOFF_MAX_MS] —— 网关挂了不该让手机空转烧电。
 */
internal class WakeBrainStream(
    private val context: Context,
    private val db: WakeDbHelper,
    private val auditLog: AnzhiAuditLog,
    private val onSpeak: (text: String) -> Unit,
) {
    @Volatile
    private var conn: HttpURLConnection? = null

    /** 断开当前连接（取消协程后调用，让阻塞的 readLine 立刻抛出来）。 */
    fun disconnect() {
        runCatching { conn?.disconnect() }
        conn = null
    }

    /** 主循环：连上就一直读，断了退避重连，直到协程被取消。 */
    suspend fun loop() {
        var backoff = SSE_BACKOFF_MIN_MS
        while (currentCoroutineContext().isActive) {
            val base = VpsConfig.apiUrl(context)
            val token = VpsConfig.apiToken(context)
            if (base.isBlank() || token.isBlank()) {
                Log.i(TAG, "网关广播没连：地址或令牌为空（等她填好再来）")
                delay(SSE_BACKOFF_MAX_MS)
                continue
            }
            try {
                val reached = readStream(base, token)
                if (reached) {
                    backoff = SSE_BACKOFF_MIN_MS
                } else {
                    Log.w(TAG, "网关广播连不上（HTTP 非 200）⇒ ${backoff}ms 后重试，逐次加倍")
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(SSE_BACKOFF_MAX_MS)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!currentCoroutineContext().isActive) return
                Log.w(TAG, "网关广播断了：${e.javaClass.simpleName} ${e.message} ⇒ ${backoff}ms 后重连")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(SSE_BACKOFF_MAX_MS)
            }
        }
    }

    /** 连上就一直读，直到对端收线或出错。 */
    private suspend fun readStream(base: String, token: String): Boolean = withContext(Dispatchers.IO) {
        val url = URL("${base.trimEnd('/')}$SSE_PATH")
        val why = mutableListOf<String>()
        val net = AnzhiVoiceOut.boundNetworkOrNull(context, why)
        val c = (net?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
        conn = c
        try {
            c.apply {
                requestMethod = "GET"
                connectTimeout = SSE_CONNECT_MS
                readTimeout = SSE_READ_MS
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("X-Anzhi-Token", token)
            }
            val code = c.responseCode
            if (code != 200) {
                val detail = runCatching {
                    c.errorStream?.readBytes()?.toString(Charsets.UTF_8)?.take(160)
                }.getOrNull() ?: ""
                Log.w(TAG, "网关广播连不上：HTTP $code $detail（${why.joinToString()}）")
                return@withContext false
            }
            Log.i(TAG, "网关广播已连上（${why.joinToString()}）")
            auditLog.log("brain_push_sse", "connected ${why.joinToString()}")

            c.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val frame = StringBuilder()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) {
                        if (frame.isNotEmpty()) {
                            try {
                                handleFrame(frame.toString())
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "处理广播帧失败，跳过这一帧: ${e.javaClass.simpleName} ${e.message}")
                            }
                            frame.setLength(0)
                        }
                    } else if (line.startsWith("data:")) {
                        frame.append(line.substring(5).trim())
                    }
                }
            }
            Log.i(TAG, "网关广播被对端收线（正常，马上重连）")
            true
        } finally {
            conn = null
            c.disconnect()
        }
    }

    /** 处理一帧。 */
    private fun handleFrame(raw: String) {
        val obj = try {
            JSONObject(raw)
        } catch (e: Exception) {
            Log.w(TAG, "网关广播来了一帧不是 JSON 的东西（${raw.length} 字）")
            return
        }
        when (obj.optString("type")) {
            "brain_push" -> {
                val text = obj.optString("text").trim()
                if (text.isEmpty()) return
                if (db.get(KEY_LAST_BRAIN_PUSH_TEXT, "") == text) {
                    Log.d(TAG, "网关广播这条已经念过（${text.length} 字）⇒ 不重复")
                    return
                }
                db.persist(KEY_LAST_BRAIN_PUSH_TEXT, text)
                Log.i(TAG, "网关推来脑侧的话（${text.length} 字）⇒ 按脑侧说")
                auditLog.log("wake_brain_say_sse", "len=${text.length}")
                onSpeak(text)
            }

            "connected" -> Log.i(TAG, "网关广播握手完成")

            else -> Unit
        }
    }
}
