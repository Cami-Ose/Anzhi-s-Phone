package com.anzhi.os.hardware

import android.content.Context
import android.util.Log
import com.anzhi.os.VpsConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把「听过一次」的结论落进记忆库（PLAN 第四节）。
 *
 * **为什么非要落这一下**：听完就扔 = 她每小时重新认识你一次。
 * PLAN 原话是「听过的必须留下，否则等于没听」。
 *
 * **存结论不存音频** —— 音频是过程，结论是她的认知。
 * 原始音频听完即弃，这里只留一句「那会儿你在敲键盘」。
 *
 * ⚠️ 只负责**递**，不替她写结论 ——
 * 结论是她听完之后自己说的，不是我从未知音频里猜的。
 */
object AnzhiHearLog {

    private const val TAG = "AnzhiHearLog"

    /**
     * 落一条「听」的记录。
     *
     * @param conclusion 她自己写的一句话。**空着就不写** ——
     *        记忆库里塞一条「听过但不知道听到了什么」比不落更坏
     * @param seconds    实际听了几秒
     * @param atMs       何时听的
     * @param where      当时在哪（位置/光线简述，可空）
     * @return true = 网关确认落进去了
     */
    fun remember(
        context: Context,
        conclusion: String,
        seconds: Int,
        atMs: Long,
        where: String = "",
    ): Boolean {
        val text = conclusion.trim()
        if (text.isEmpty()) {
            Log.w(TAG, "结论是空的，不落 —— 宁可没有这条记忆")
            return false
        }

        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.d(TAG, "没落记忆：网关地址或令牌为空")
            return false
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/api/hear_note")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 25_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", token)
            }

            val body = JSONObject().apply {
                put("conclusion", text.take(400))
                put("seconds", seconds)
                put("at", atMs / 1000)
                if (where.isNotBlank()) put("where", where.take(120))
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code != 200) {
                Log.w(TAG, "落记忆失败：HTTP $code")
                return false
            }
            val resp = c.inputStream.bufferedReader().use { it.readText() }
            val ok = runCatching { JSONObject(resp).optBoolean("stored", false) }
                .getOrDefault(false)
            Log.i(TAG, "落记忆：「听」${seconds}s → stored=$ok")
            ok
        } catch (e: Exception) {
            Log.w(TAG, "落记忆异常：${e.javaClass.simpleName} ${e.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** 拼记忆库要的那几个字段 —— 网关那边按这个形状转给 `/api/entries/create`。 */
    internal fun entryBody(
        conclusion: String, seconds: Int, atMs: Long, where: String
    ): JSONObject {
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(atMs))

        val parts = ArrayList<String>()
        parts.add("【听过一次】$stamp，听了约 $seconds 秒。")
        if (where.isNotBlank()) parts.add("当时：$where")
        parts.add("她的判断：$conclusion")

        val content = parts.joinToString("\n")
        val tags = JSONArray().apply {
            put("听")
            put("耳朵")
        }
        return JSONObject().apply {
            put("category", "时效")
            put("sub_category", "事件")
            put("content", content)
            put("original", content)
            put("tags", tags)
            put("source_title", "安知手机·听")
            put("track", "pending")
        }
    }
}
