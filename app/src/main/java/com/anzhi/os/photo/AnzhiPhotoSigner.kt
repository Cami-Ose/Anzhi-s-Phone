package com.anzhi.os.photo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import com.anzhi.os.VpsConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 拍照 → 安知看图 → 她在角落签一句（PLAN 第六节）。
 *
 * **这一半（手机端）只做三件事**：把图缩到能给模型看的尺寸、递上去、
 * 拿到她的话之后交给网关的 `/api/photo/sign` 排字。
 * 排字本身在 VPS 侧（字体现成，样式好调）。
 *
 * ⚠️ **看不到就失败，不许拿模板凑**。
 * PLAN 原文：「她要是没看到图（模型不支持视觉/线路挂了），这一版不签名 ——
 * 不拿时间地点去猜一句话，那是模板不是她写的。」
 *
 * 所以 [signComment] 返回 null 时，调用方必须报「这次没签上」，
 * **绝对不能**自己编一句描述风景的话贴上去 —— 那是模板，不是她写的。
 */
object AnzhiPhotoSigner {

    private const val TAG = "AnzhiPhotoSigner"

    /** 递给模型看的那张：缩到 640 宽（和网关 `_anzhi_shrink_jpeg` 同一口径）。 */
    const val PREVIEW_WIDTH = 640

    /** 她写的那句话最多这么长，和网关的上限一致。 */
    const val MAX_COMMENT_CHARS = 24

    /** 缩略图：递给安知看的那张（JPEG，640 宽）。 */
    fun previewForModel(context: Context, file: File): ByteArray? {
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            if (opts.outWidth <= 0) {
                Log.w(TAG, "读不出图宽: ${file.name}")
                return null
            }
            var sample = 1
            while (opts.outWidth / (sample * 2) >= PREVIEW_WIDTH) sample *= 2
            val bmp = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            ) ?: return null

            val scaled = if (bmp.width > PREVIEW_WIDTH) {
                val h = (bmp.height.toFloat() * PREVIEW_WIDTH / bmp.width).toInt()
                    .coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, PREVIEW_WIDTH, h, true).also {
                    if (it !== bmp) bmp.recycle()
                }
            } else {
                bmp
            }

            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            scaled.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "缩图失败: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    /** base64 一行，直接塞进 `messages[].images`。 */
    fun previewBase64(context: Context, file: File): String? =
        previewForModel(context, file)?.let {
            Base64.encodeToString(it, Base64.NO_WRAP)
        }

    /**
     * 她看完图写的那句话，**验一遍再往下走**。
     *
     * 返回 null 表示「这次没签上」—— 空、太长、或者明显不是话，都不签。
     * 宁可这张照片没签名，也不要一张贴着模板话的照片。
     */
    fun sanitizeComment(raw: String?): String? {
        val t = (raw ?: "").trim()
        if (t.isEmpty()) return null
        if (t.length > MAX_COMMENT_CHARS) return null
        // 只有标点/符号 = 不是话
        if (t.none { it.isLetterOrDigit() }) return null
        return t
    }

    /**
     * 把「原图 + 她的话」交给网关排字并**存进相册**。
     *
     * 网关那边不是把图原样回给我 —— 它排完字直接 `gallery_store.add_image`，
     * 回的是 `{ok, item:{url,...}, signed:true}`。所以这里返回的是**相册里的地址**，
     * 让她能说「签好了，在相册里」。
     *
     * @param withSignature 带不带「—— 安知」—— 哪版好看由她定，这里只是把开关传下去
     * @return 相册里那张的地址；任何一步不成就 null（**不假装签过**）
     */
    fun signViaVps(
        context: Context,
        original: File,
        comment: String,
        withSignature: Boolean,
    ): String? {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.d(TAG, "没签：网关地址或令牌为空")
            return null
        }
        val clean = sanitizeComment(comment) ?: return null

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/api/photo/sign")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15_000
                readTimeout = 60_000
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("X-Anzhi-Token", token)
            }

            val bytes = shrinkForUpload(original)
            val body = JSONObject().apply {
                put("image_b64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                put("text", clean)
                put("with_signature", withSignature)
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code != 200) {
                Log.w(TAG, "签名失败：HTTP $code")
                return null
            }
            val resp = c.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(resp)
            if (!o.optBoolean("ok", false)) {
                Log.w(TAG, "网关说没签成: ${o.optString("error", "")}")
                return null
            }
            val item = o.optJSONObject("item")
            val photoUrl = item?.optString("url", "") ?: ""
            if (photoUrl.isEmpty()) {
                Log.w(TAG, "网关说签了但没给相册地址")
                return null
            }
            Log.i(TAG, "签好了：$photoUrl")
            photoUrl
        } catch (e: Exception) {
            Log.w(TAG, "签名异常：${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    /** 上行前缩到 1600 宽 —— 签名按图宽 2.6% 排字，1600 够清楚，再大只是流量。 */
    private fun shrinkForUpload(file: File): ByteArray {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 1600) return file.readBytes()

        var sample = 1
        while (opts.outWidth / (sample * 2) >= 1600) sample *= 2
        val bmp = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample }
        ) ?: return file.readBytes()
        val w = minOf(bmp.width, 1600)
        val h = (bmp.height.toFloat() * w / bmp.width).toInt().coerceAtLeast(1)
        val scaled = if (bmp.width > w) {
            Bitmap.createScaledBitmap(bmp, w, h, true).also { if (it !== bmp) bmp.recycle() }
        } else {
            bmp
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, 92, out)
        scaled.recycle()
        return out.toByteArray()
    }
}
