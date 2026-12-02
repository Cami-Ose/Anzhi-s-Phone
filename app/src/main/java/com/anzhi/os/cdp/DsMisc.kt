package com.anzhi.os.cdp

/* ---- 截图与 UI 树：screencap / AnzhiCore / base64 截断 / 降质（自 DsExecutor） ---- */

import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Display
import com.anzhi.os.AnzhiManagerService
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 截图通道：AnzhiCore 优先，退回 screencap；base64 超限先降质再说。
 *
 * 依赖只有一个 context —— 与 DsExecutor 的动作决策完全无关，所以单独拎出来。
 */
internal class DsShots(
    private val context: android.content.Context,
    private val readTree: () -> String,
) {

    companion object {
        private const val TAG = "DsExecutor"
        private const val MAX_SCREENSHOT_B64_CHARS = 1_200_000
        private const val SCREENSHOT_TIMEOUT_SEC = 30L
        private const val KILL_GRACE_SEC = 2L
    }

    private fun briefErr(e: Throwable): String {
        val t = e.javaClass.simpleName.ifBlank { "throwable" }
        val m = e.message?.takeIf { it.isNotBlank() } ?: return t
        return "$t: $m"
    }

    // ── screenshot ──

    /** screenshot：screencap 截图 → base64 → 截断（200KB 上限）→ 删临时文件。 */
    suspend fun executeScreenshotTool(): String {

        coreCapture()?.let { return it }

        val candidates = mutableListOf<File>()
        val cacheDir = context.cacheDir
        if (cacheDir != null) {
            candidates.add(File(cacheDir, "anzhi_shot.png"))
        }

        candidates.add(File("/data/local/tmp", "anzhi_shot.png"))

        var created: File? = null
        try {
            for (file in candidates) {

                var process: Process? = null
                try {
                    file.parentFile?.mkdirs()
                    val p = Runtime.getRuntime().exec(arrayOf("screencap", "-p", file.absolutePath))
                    process = p
                    val finished = p.waitFor(SCREENSHOT_TIMEOUT_SEC, java.util.concurrent.TimeUnit.SECONDS)
                    if (!finished) {

                        try { p.destroyForcibly() } catch (_: Exception) {}
                        try { p.waitFor(KILL_GRACE_SEC, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
                        try { p.inputStream.close() } catch (_: Exception) {}
                        try { p.errorStream.close() } catch (_: Exception) {}
                        Log.w(TAG, "screencap 超时: ${file.absolutePath}")
                        file.delete()
                        continue
                    }

                    try { p.inputStream.close() } catch (_: Exception) {}
                    try { p.errorStream.close() } catch (_: Exception) {}
                    try { p.outputStream.close() } catch (_: Exception) {}
                    if (file.exists() && file.length() > 0L) {
                        created = file
                        break
                    }
                    file.delete()
                } catch (e: Exception) {
                    try { process?.destroyForcibly() } catch (_: Exception) {}
                    try { process?.inputStream?.close() } catch (_: Exception) {}
                    try { process?.errorStream?.close() } catch (_: Exception) {}
                    try { process?.outputStream?.close() } catch (_: Exception) {}
                    Log.w(TAG, "screencap 路径不可用 ${file.absolutePath}: ${e.message}")
                }
            }

            val file = created ?: return "ERROR: screencap 未生成截图文件"
            val bytes = file.readBytes()
            return shotResult(bytes, "screencap")
        } catch (e: Exception) {
            Log.e(TAG, "截图失败: ${briefErr(e)}")
            return "ERROR: ${briefErr(e)}"
        } finally {
            try { created?.delete() } catch (_: Exception) {}
        }
    }

    /** get_ui_tree：读无障碍给的**语义 UI 树**（文本、归一化坐标、可点/可编辑/可滚动） */
    fun executeUiTreeTool(): String = readTree()

    /** 走 AnzhiCore 截屏。 */
    fun coreCapture(): String? = try {
        val pfd = AnzhiManagerService.coreProxy?.captureScreen(Display.DEFAULT_DISPLAY)
        val bytes = pfd?.let { ParcelFileDescriptor.AutoCloseInputStream(it).use { s -> s.readBytes() } }
        if (bytes == null || bytes.isEmpty()) {
            Log.w(TAG, "AnzhiCore 截图不可用，退回 screencap")
            null
        } else {
            Log.d(TAG, "AnzhiCore 截图成功: ${bytes.size} bytes")

            AnzhiManagerService.sharedAuditLog?.log("screencap_core", "bytes=${bytes.size}")
            shotResult(bytes, "core")
        }
    } catch (e: Exception) {
        Log.w(TAG, "AnzhiCore 截图异常，退回 screencap: ${e.message}")
        null
    }

    /** 截图字节 → base64 字符串；超过回传上限返回 **null**（调用方据此报错）。 */
    fun encodeCapped(bytes: ByteArray): String? {
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        if (b64.length > MAX_SCREENSHOT_B64_CHARS) {
            Log.w(TAG, "截图 base64 超上限: ${b64.length} > $MAX_SCREENSHOT_B64_CHARS")
            return null
        }
        return b64
    }

    /** 截图成功/失败统一收口：超限先降质重编码，还超就给能照着做的错误，不给半张图 */
    fun shotResult(bytes: ByteArray, source: String): String {
        val raw = encodeCapped(bytes)
        if (raw != null) {
            Log.d(TAG, "$source 截图成功: ${bytes.size} bytes → b64 ${raw.length}")
            return "ok: $raw"
        }

        val shrunk = shrinkToJpeg(bytes)
        if (shrunk != null) {
            val b64 = encodeCapped(shrunk)
            if (b64 != null) {
                Log.i(TAG, "$source 截图超限，已降质 JPEG: ${bytes.size} → ${shrunk.size} bytes")
                return "ok: $b64"
            }
        }
        return "ERROR: 截图太大（降质后仍超 $MAX_SCREENSHOT_B64_CHARS 字符）" +
            "⇒ 没法整张回传。改用 get_ui_tree 看界面（它有文字和坐标，够点）"
    }

    /** PNG/原图 → 最多 640 宽、JPEG q75 的字节；任何一步失败返回 null */
    fun shrinkToJpeg(bytes: ByteArray, maxWidth: Int = 640, quality: Int = 75): ByteArray? {
        return try {
            val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            val w = opts.outWidth
            if (w <= 0) return null

            var sample = 1
            while (w / sample > maxWidth * 2) sample *= 2
            val decodeOpts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                ?: return null
            try {
                val scaled = if (bmp.width > maxWidth) {
                    val h = (bmp.height.toLong() * maxWidth / bmp.width).toInt().coerceAtLeast(1)
                    android.graphics.Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
                } else bmp
                try {
                    val out = java.io.ByteArrayOutputStream()
                    scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, out)
                    out.toByteArray()
                } finally {
                    if (scaled !== bmp) try { scaled.recycle() } catch (_: Exception) {}
                }
            } finally {
                try { bmp.recycle() } catch (_: Exception) {}
            }
        } catch (e: Exception) {
            Log.w(TAG, "截图降质失败: ${briefErr(e)}")
            null
        }
    }
}
