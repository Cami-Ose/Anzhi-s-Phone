package com.anzhi.os.action

import android.content.Context
import android.util.Log
import com.anzhi.os.VpsConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把本机攒着的便签和记忆递上云（`AnzhiLocalStore.pendingPush()`）。
 *
 * 为什么要有这一层：`note` / `remember` 两个动作落地时手机可能没网、网关可能没起来 ——
 * 那些条目就一直躺在本地库里，**没有任何东西会把它们送出去**。
 * 递成功的才标 pushed，没递成的下次还带（那一格是 `pendingPush` 的 `pushed = 0` 条件）。
 *
 * 只有记忆走云端记事板：便签本来就该出现在她手机的仪表盘上（`DashboardFeeds` 直接读本机库），
 * 递上去是为了让她在网页那边也看得见。
 */
object AnzhiLocalPush {

    private const val TAG = "AnzhiLocalPush"

    /**
     * 递一轮。
     *
     * @return 成功递上去的条数；网关没配 / 没网 → 0（**不标 pushed**，下次还试）
     */
    fun pushPending(context: Context, store: AnzhiLocalStore = AnzhiLocalStore.of(context)): Int {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.d(TAG, "没递：网关地址或令牌为空（条目继续留在本机）")
            return 0
        }

        val items = try {
            store.pendingPush()
        } catch (e: Exception) {
            Log.w(TAG, "读待递列表失败: ${e.javaClass.simpleName} ${e.message}")
            return 0
        }
        if (items.length() == 0) return 0

        var ok = 0
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val kind = o.optString("kind")
            when (kind) {
                // 便签 → brain 的记事板（add，标题去重由 notepad_store 自己做）
                "note" -> {
                    val title = o.optString("text").trim()
                    if (title.isEmpty()) continue
                    if (postNotepad(base, token, title)) {
                        store.markPushed(kind, o.optLong("id"))
                        ok++
                    }
                }
                // 记忆条目云端没有对应表 —— 只有 note 有落点，其余留着（不假装递成功了）
                else -> Log.d(TAG, "「$kind」还没有上云的落点，留在本机（id=${o.optLong("id")}）")
            }
        }

        if (ok > 0) Log.i(TAG, "递上去 $ok 条（共 ${items.length()} 条待递）")
        return ok
    }

    /** 往记事板追加一条。网关 200 且 ok=true 才算成。 */
    private fun postNotepad(base: String, token: String, title: String): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/api/brain/notepad")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", token)
            }
            val body = JSONObject().apply {
                put("action", "add")
                put("title", title)
                put("source", "phone")
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code != 200) {
                Log.w(TAG, "便签上行失败：HTTP $code（${title.take(30)}）")
                return false
            }
            val resp = c.inputStream.bufferedReader().use { it.readText() }
            val ok = runCatching { JSONObject(resp).optBoolean("ok", false) }.getOrDefault(false)
            if (!ok) Log.w(TAG, "便签上行没被记事板收下：${resp.take(120)}")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "便签上行异常：${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }
}
