package com.anzhi.os.action

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.ZipFile

/**
 * 接口表：读已装 APK 的 manifest，攒出 `scheme → 包名`（PLAN 第二节，`open_target` 的基础件）。
 *
 * 为什么不能只用 `PackageManager`：
 * - `ActivityInfo.intentFilter` / `PackageItemInfo.filter` 是 `@hide`，公开 SDK 读不到；
 * - `queryIntentActivities` 必须**先知道 scheme** 才能反查 —— 我们要做的正是「不知道也要列出来」。
 *
 * 所以只能自己解 APK 里的二进制 `AndroidManifest.xml`（AXML）。
 * 这套解析的算法先在 Python 里跟 androguard 逐字节对过（4 个真 APK，0 条不符），再搬过来。
 */
object AnzhiIntentTable {

    private const val TAG = "AnzhiIntentTable"

    private const val MAX_STR = 120
    private const val MAX_ENTRIES_PER_PKG = 40

    // ── AXML chunk 类型 ──
    private const val RES_XML_TYPE = 0x0003
    private const val RES_STRING_POOL = 0x0001
    private const val RES_XML_RESOURCE_MAP = 0x0180
    private const val RES_XML_START_ELEMENT = 0x0102

    // ── android 属性资源 ID（编译后属性名会变成这些 ID）──
    private const val ATTR_NAME = 0x01010003
    private const val ATTR_SCHEME = 0x01010027
    private const val ATTR_HOST = 0x01010028

    /** `file` / `content` 等于给自己开后门；`http(s)` 是浏览器，进表没用。 */
    private val USELESS_SCHEMES = setOf(
        "file", "content", "http", "https", "about", "javascript", "data", "blob"
    )

    /**
     * 扫全机已装应用，攒出接口表。
     *
     * @param onlyInstalled 只看用户装的应用（系统应用几百个、scheme 也没什么用）
     */
    fun build(context: Context, onlyInstalled: Boolean = true): JSONArray {
        val pm = context.packageManager
        val out = JSONArray()

        val packages = try {
            pm.getInstalledPackages(0)
        } catch (e: Exception) {
            Log.w(TAG, "取包列表失败: ${e.javaClass.simpleName}")
            return out
        }

        var scanned = 0
        for (p in packages) {
            val ai = p.applicationInfo ?: continue
            val isSystem = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            if (onlyInstalled && isSystem) continue

            val entries = entriesFromApk(ai.sourceDir)
            if (entries.length() == 0) continue
            scanned++

            out.put(JSONObject().apply {
                put("package", p.packageName)
                put("label", labelOf(pm, p.packageName))
                put("entries", entries)
            })
        }

        Log.i(TAG, "接口表：$scanned 个包带 scheme")
        return out
    }

    /** 解一个 APK 的 manifest，只留能用的 scheme。解不开就返回空 —— 不猜。 */
    private fun entriesFromApk(apkPath: String?): JSONArray {
        val out = JSONArray()
        if (apkPath.isNullOrEmpty()) return out
        val found = try {
            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: return out
                parseAxmlSchemes(zip.getInputStream(entry).readBytes())
            }
        } catch (e: Exception) {
            Log.d(TAG, "解 $apkPath 失败: ${e.javaClass.simpleName}")
            return out
        }
        for ((scheme, host) in found) {
            if (out.length() >= MAX_ENTRIES_PER_PKG) break
            if (scheme in USELESS_SCHEMES) continue
            out.put(JSONObject().apply {
                put("scheme", cut(scheme))
                if (host.isNotEmpty()) put("host", cut(host))
            })
        }
        return out
    }

    /**
     * 纯字节解 AXML，返回 manifest 里所有 `<data android:scheme android:host>`。
     *
     * 不处理 getAttributeNamespace —— 编译后属性名会塌成资源 ID，
     * 靠 `ATTR_SCHEME`/`ATTR_HOST` 认比靠名字可靠。
     */
    private fun parseAxmlSchemes(raw: ByteArray): Set<Pair<String, String>> {
        val out = LinkedHashSet<Pair<String, String>>()
        if (raw.size < 8) return out
        if (u16(raw, 0) != RES_XML_TYPE) return out

        // 扫一遍 chunk，先拿字符串池和资源 ID 表
        var off = 8
        var strings: List<String> = emptyList()
        var resmap: IntArray = IntArray(0)
        val chunks = ArrayList<IntArray>()   // [type, offset, headerSize, size]

        while (off + 8 <= raw.size) {
            val type = u16(raw, off)
            val hsize = u16(raw, off + 2)
            val size = i32(raw, off + 4)
            if (size < 8 || off + size > raw.size) break
            chunks.add(intArrayOf(type, off, hsize, size))
            off += size
        }
        for (c in chunks) {
            when (c[0]) {
                RES_STRING_POOL -> strings = parseStringPool(raw, c[1], c[3])
                RES_XML_RESOURCE_MAP -> {
                    val n = (c[3] - c[2]) / 4
                    resmap = IntArray(n) { i32(raw, c[1] + c[2] + it * 4) }
                }
            }
        }
        if (strings.isEmpty()) return out

        fun s(i: Int): String = if (i in strings.indices) strings[i] else ""

        var scheme = ""
        var host = ""
        for (c in chunks) {
            if (c[0] != RES_XML_START_ELEMENT) continue
            val ext = c[1] + c[2]
            if (ext + 20 > raw.size) continue
            val nameIdx = i32(raw, ext + 4)
            val attrStart = u16(raw, ext + 8)
            val attrSize = u16(raw, ext + 10)
            val attrCount = u16(raw, ext + 12)
            if (attrSize <= 0) continue

            val tag = s(nameIdx)
            val base = ext + attrStart

            var thisScheme: String? = null
            var thisHost: String? = null
            for (i in 0 until attrCount) {
                val a = base + i * attrSize
                if (a + 20 > raw.size) break
                val nmIdx = i32(raw, a + 4)
                val vtype = raw[a + 15].toInt() and 0xFF
                val vdata = i32(raw, a + 16)
                val attrId = if (nmIdx in resmap.indices) resmap[nmIdx] else 0

                when (attrId) {
                    ATTR_SCHEME -> if (vtype == 0x03) thisScheme = s(vdata)
                    ATTR_HOST -> if (vtype == 0x03) thisHost = s(vdata)
                    ATTR_NAME -> { /* 界面名，暂不用 */ }
                }
            }

            if (tag == "data") {
                // scheme 和 host 可能在同一条 <data> 上，也可能分两条
                if (thisScheme != null) scheme = thisScheme
                if (thisHost != null) host = thisHost
                if (scheme.isNotEmpty()) {
                    out.add(scheme to host)
                    if (thisScheme == null) scheme = ""
                    if (thisHost == null) host = ""
                }
            }
        }
        return out
    }

    /** 解 RES_STRING_POOL，UTF-8 / UTF-16 两种编码都要认。 */
    private fun parseStringPool(buf: ByteArray, off: Int, size: Int): List<String> {
        if (off + 28 > buf.size) return emptyList()
        val hsize = u16(buf, off + 2)
        val count = i32(buf, off + 8)
        val flags = i32(buf, off + 16)
        val stringsStart = i32(buf, off + 20)
        if (count <= 0 || count > 200000) return emptyList()
        val isUtf8 = (flags and 0x100) != 0
        val base = off + stringsStart

        val result = ArrayList<String>(count)
        for (i in 0 until count) {
            val optOff = off + hsize + i * 4
            if (optOff + 4 > buf.size) { result.add(""); continue }
            var p = base + i32(buf, optOff)
            if (p < 0 || p >= buf.size) { result.add(""); continue }
            try {
                result.add(
                    if (isUtf8) {
                        // 先跳过 UTF-16 长度，再读 UTF-8 字节长度
                        var len = buf[p].toInt() and 0xFF
                        p += if (len and 0x80 != 0) 2 else 1
                        len = buf[p].toInt() and 0xFF
                        if (len and 0x80 != 0) {
                            len = ((len and 0x7F) shl 8) or (buf[p + 1].toInt() and 0xFF)
                            p += 2
                        } else {
                            p += 1
                        }
                        val end = minOf(p + len, buf.size)
                        String(buf, p, end - p, Charsets.UTF_8)
                    } else {
                        var len = u16(buf, p)
                        p += if (len and 0x8000 != 0) 4 else 2
                        val end = minOf(p + len * 2, buf.size)
                        String(buf, p, end - p, Charsets.UTF_16LE)
                    }
                )
            } catch (e: Exception) {
                result.add("")
            }
        }
        return result
    }

    private fun u16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun i32(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)

    /**
     * 按「包名 / 应用名 / 直接给 URI」解析出一条**真能打开的** Intent。
     *
     * @param path 给 scheme 补的路径（如 `dl/scan`）
     * @return 解析不到就 null —— 不硬造一条没人接的
     */
    fun resolve(context: Context, target: String, path: String = ""): Intent? {
        val t = target.trim()
        if (t.isEmpty()) return null
        val pm = context.packageManager

        if (t.contains("://")) {
            return intentForUri(pm, Uri.parse(if (path.isBlank()) t else joinUri(t, path)))
        }

        val pkg = if (t.contains('.')) t else packageForLabel(pm, t) ?: return null

        val entries = entriesFromApk(sourceDirOf(pm, pkg))
        for (i in 0 until entries.length()) {
            val sc = entries.optJSONObject(i)?.optString("scheme", "") ?: continue
            if (sc.isEmpty() || sc in USELESS_SCHEMES) continue
            val uri = Uri.parse(if (path.isBlank()) "$sc://" else "$sc://$path")
            intentForUri(pm, uri)?.let { return it }
        }

        return try {
            pm.getLaunchIntentForPackage(pkg)?.apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        } catch (e: Exception) {
            null
        }
    }

    /** 光造 intent 不代表有人接得住 —— 先 resolveActivity，解析不到就 null。 */
    private fun intentForUri(pm: PackageManager, uri: Uri): Intent? {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null) intent else null
        } catch (e: Exception) {
            Log.w(TAG, "解析 $uri 失败: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun sourceDirOf(pm: PackageManager, pkg: String): String? =
        try {
            pm.getApplicationInfo(pkg, 0)?.sourceDir
        } catch (e: Exception) {
            null
        }

    private fun joinUri(base: String, path: String): String {
        val b = base.trimEnd('/')
        val p = path.trimStart('/')
        return if (b.endsWith("://")) "$b$p" else "$b/$p"
    }

    private fun packageForLabel(pm: PackageManager, label: String): String? {
        val packages = try {
            pm.getInstalledPackages(0)
        } catch (e: Exception) {
            return null
        }
        val lower = label.lowercase()
        var contains: String? = null
        for (p in packages) {
            val ai = p.applicationInfo ?: continue
            val l = try {
                pm.getApplicationLabel(ai).toString()
            } catch (e: Exception) {
                continue
            }
            if (l.equals(label, ignoreCase = true)) return p.packageName
            if (contains == null && l.lowercase().contains(lower)) contains = p.packageName
        }
        return contains
    }

    private fun labelOf(pm: PackageManager, pkgName: String): String =
        try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkgName, 0)).toString()
        } catch (e: Exception) {
            pkgName
        }

    private fun cut(s: String): String = if (s.length > MAX_STR) s.substring(0, MAX_STR) else s
}
