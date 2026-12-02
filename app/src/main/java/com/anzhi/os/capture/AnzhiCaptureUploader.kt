package com.anzhi.os.capture

import android.content.Context
import android.util.Log
import com.anzhi.os.VpsConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 把「明面看得见的东西」递到 VPS 私有盘（PLAN 第三节）。
 *
 * 「明面」= 她正开着、屏幕上就摆着的内容：UI 树里的文字、通知、截图的元信息。
 * 不碰私有目录、不读别的 App 的存储、不收图片字节。
 *
 * ⚠️ 三个不能省的判断，每个都对应一种「悄悄漏出去」：
 * ① 包名黑名单（银行/支付/密码管理器）—— 屏幕上是什么都不该上云
 * ② 只认三种 kind —— 别的字段哪天漏进来也发不出去
 * ③ 敏感焦点（密码框）在屏时整屏都不抓 —— 见 `hasPasswordFocus`
 */
object AnzhiCaptureUploader {

    private const val TAG = "AnzhiCapture"

    /** 跟网关 `CAPTURE_KINDS` 一一对应。 */
    val KINDS = setOf("ui_tree", "notification", "screenshot_meta")

    /** 跟网关 `CAPTURE_PKG_DENY` 同构；两边都挡，因为一个守卫迟早坏。 */
    private val PKG_DENY = listOf(
        "bank", "pay", "wallet", "alipay", "unionpay", "password",
        "keepass", "bitwarden", "1password", "authenticator",
    )

    /** 这个包名该不该抓。 */
    fun isAllowedPackage(pkg: String?): Boolean {
        val p = (pkg ?: "").trim().lowercase()
        if (p.isEmpty()) return false
        return PKG_DENY.none { p.contains(it) }
    }

    /**
     * 发一批上去。
     *
     * @return 成功存了几条；-1 表示没发（配置缺失/没有可发的）
     */
    fun upload(context: Context, items: List<JSONObject>): Int {
        val payload = JSONArray()
        items.forEach { it ->
            val kind = it.optString("kind", "")
            if (kind !in KINDS) {
                Log.d(TAG, "跳过不认识的 kind: $kind")
                return@forEach
            }
            if (!isAllowedPackage(it.optString("package", ""))) {
                Log.d(TAG, "跳过不该上云的包: ${it.optString("package", "")}")
                return@forEach
            }
            payload.put(it)
        }
        if (payload.length() == 0) return -1

        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.d(TAG, "没上行：网关地址或令牌为空")
            return -1
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL("${base.trimEnd('/')}/api/capture")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 20_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", token)
            }
            val body = JSONObject().apply { put("items", payload) }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code != 200) {
                Log.w(TAG, "上行失败：HTTP $code")
                return -1
            }
            val resp = c.inputStream.bufferedReader().use { it.readText() }
            val stored = runCatching { JSONObject(resp).optInt("stored", 0) }.getOrDefault(0)
            Log.i(TAG, "已上行 $stored 条（发出 ${payload.length()} 条）")
            return stored
        } catch (e: Exception) {
            Log.w(TAG, "上行异常：${e.javaClass.simpleName} ${e.message}")
            return -1
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 把一份 UI 树（`AnzhiAccessibility.getUITreeCompact()` 的产物）压成可上行的一条。
     *
     * ⚠️ `nodes` 是**字符串数组**，每项长这样：
     *   `class=EditText text='账号' id=et_account norm=[0.5,0.30]`
     *   `class=EditText text='••••' password norm=[0.5,0.40]`
     * 不是对象 —— 早先按对象取字段，类型永远对不上，
     * 结果**密码框永远拦不住、整行连原文一起上行**。现在按字符串解析。
     *
     * 树里若有 `password` 标记的节点，**整份丢掉**（不是遮掉那几个字）——
     * 密码框旁边是什么，往往比密码本身还说明问题。
     */
    fun uiTreeToItem(tree: JSONObject, nowMs: Long = System.currentTimeMillis()): JSONObject? {
        if (tree.has("error")) return null
        val pkg = tree.optString("app", "")
        if (!isAllowedPackage(pkg)) return null

        val nodes = tree.optJSONArray("nodes") ?: return null
        val lines = ArrayList<String>(nodes.length())
        var sawPassword = false
        for (i in 0 until nodes.length()) {
            val line = nodes.optString(i, "")
            if (line.isEmpty()) continue
            val (text, isPassword) = parseNodeLine(line)
            if (isPassword) sawPassword = true
            if (text.isNotEmpty()) lines.add(text)
        }
        if (sawPassword) {
            Log.i(TAG, "屏幕上有密码框，整份不抓（$pkg）")
            return null
        }
        if (lines.isEmpty()) return null

        return JSONObject().apply {
            put("kind", "ui_tree")
            put("package", pkg)
            put("title", tree.optString("title", ""))
            put("text", lines.joinToString("\n"))
            put("ts", nowMs)
        }
    }

    /**
     * 一条通知 → 一个可上行的 item。
     *
     * 只取标题和正文，**不取 extras、不取图标、不取 intent** ——
     * 通知栏里能翻出原始 Intent 和 PendingIntent，那等于把别人的应用数据捎上去。
     * 包名照走 [isAllowedPackage]：银行、密码管理器发来的通知不该离开本机。
     */
    fun notificationToItem(pkg: String, title: String, text: String,
                           nowMs: Long = System.currentTimeMillis()): JSONObject? {
        if (!isAllowedPackage(pkg)) return null
        val body = text.trim()
        if (body.isEmpty()) return null

        return JSONObject().apply {
            put("kind", "notification")
            put("package", pkg)
            put("title", title.trim())
            put("text", body)
            put("ts", nowMs)
        }
    }

    /**
     * 从一行节点里取 (可见文字, 是不是密码框)。
     *
     * 判断 `password` 标记前**先把 `text='…'` 和 `desc='…'` 的内容剥掉** ——
     * 否则一个写着「密码框里写着 password 这个词」的普通输入框会被误判成密码框，
     * 那样她连正常界面都抓不了。
     */
    private fun parseNodeLine(line: String): Pair<String, Boolean> {
        val bare = STRING_FIELD_RE.replace(line, "")
        val isPassword = PASSWORD_TOKEN_RE.containsMatchIn(bare)
        val text = TEXT_FIELD_RE.find(line)?.groupValues?.getOrNull(1)?.trim() ?: ""
        return text to isPassword
    }

    private val STRING_FIELD_RE = Regex("""\b(?:text|desc)='(?:[^'\\]|\\.)*'""")
    private val TEXT_FIELD_RE = Regex("""\btext='((?:[^'\\]|\\.)*)'""")
    private val PASSWORD_TOKEN_RE = Regex("""(?:^|\s)password(?:\s|$)""")

    /**
     * 截图只记元信息。
     *
     * **像素不上行** —— 图片不进这个库（PLAN「私有存」指的是文字，不是把她的屏幕搬上云）。
     * 记下来是为了让她知道「那一刻屏幕上大概是什么样」，而不是重看那张图。
     */
    fun screenshotMeta(pkg: String, width: Int, height: Int, bytes: Int,
                       nowMs: Long = System.currentTimeMillis()): JSONObject? {
        if (!isAllowedPackage(pkg)) return null
        return JSONObject().apply {
            put("kind", "screenshot_meta")
            put("package", pkg)
            put("title", "")
            put("text", "")
            put("meta", "w=$width h=$height bytes=$bytes")
            put("ts", nowMs)
        }
    }
}
