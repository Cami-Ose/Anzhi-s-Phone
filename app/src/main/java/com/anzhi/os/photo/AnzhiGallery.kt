package com.anzhi.os.photo

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 看相册（PLAN 第四节 `picture`）。
 *
 * **只读**：列最近的照片、拿某一张的信息、递一张的路径给签名链路。
 * 不删、不改、不建相册 —— 相册是她的东西，安知只看得见。
 *
 * ⚠️ 用 `MediaStore` 而不是扫文件系统：Android 10+ 之后直接读
 * `/sdcard/DCIM` 目录会被 scoped storage 挡住（系统签名能绕过，但那是在跟系统赌），
 * `MediaStore` 是正门，而且顺带拿到时间、尺寸、相册名。
 */
object AnzhiGallery {

    private const val TAG = "AnzhiGallery"

    /** 一次最多列这么多 —— 她问「最近拍了什么」，给 50 张已经够多。 */
    const val DEFAULT_LIMIT = 20
    private const val MAX_LIMIT = 100

    /**
     * 上一次查询是不是**出错**了（`false` = 真的查通了，空就是真的空）。
     *
     * 不加这个的话，「相册一张都没有」和「没权限查不到」在调用方看来是同一件事 ——
     * 她会听到「相册里没有照片」，然后以为自己手机里真没照片。
     * `MediaStore` 没权限时抛 `SecurityException`，`catch` 住就当空数组返回了，
     * 那是最坏的一种「静默成功」。
     */
    @Volatile
    var lastQueryFailed: Boolean = false
        private set

    /**
     * 最近的照片（**不含被 system 标记隐藏的**）。
     *
     * 按 `DATE_ADDED` 倒序 —— 用 `DATE_TAKEN` 会漏掉「从别处存进来的图」（那类没有拍摄时间）。
     */
    fun recent(context: Context, limit: Int = DEFAULT_LIMIT): JSONArray {
        val out = JSONArray()
        lastQueryFailed = false
        val n = limit.coerceIn(1, MAX_LIMIT)
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )

        try {
            // 限条数走 Bundle + QUERY_ARG_LIMIT：ContentResolver.query 的第 6 个参数是
            // CancellationSignal，不是 limit（传字符串编不过）
            val args = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC")
                putInt(ContentResolver.QUERY_ARG_LIMIT, n)
            }
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, args, null
            )?.use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("id", c.getLong(0))
                        put("name", c.getString(1) ?: "")
                        put("added_at", c.getLong(2) * 1000)   // MediaStore 是秒
                        put("width", c.getInt(3))
                        put("height", c.getInt(4))
                        put("album", c.getString(5) ?: "")
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "列相册失败: ${e.javaClass.simpleName} ${e.message}")
            lastQueryFailed = true
        }
        return out
    }

    /** 某一张的 content URI（`content://media/external/images/media/<id>`）。 */
    fun uriOf(id: Long): Uri =
        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

    /**
     * 某一张的本地路径。
     *
     * `_data` 这个列在 Android 10+ 官方标记为弃用，但系统签名下仍然读得到 ——
     * 签名链（[AnzhiPhotoSigner]）要的是 `File`，不是 `Uri`，所以必须拿到路径。
     * 读不到就返回 null，**不拿一个 content:// 假路径糊过去**。
     */
    fun pathOf(context: Context, id: Long): String? = try {
        context.contentResolver.query(
            uriOf(id), arrayOf(MediaStore.Images.Media.DATA), null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null }
    } catch (e: Exception) {
        Log.w(TAG, "取路径失败（id=$id）: ${e.javaClass.simpleName} ${e.message}")
        null
    }

    /** 最近一张的 id，没有就 -1。 */
    fun latestId(context: Context): Long {
        val arr = recent(context, 1)
        return if (arr.length() > 0) arr.getJSONObject(0).optLong("id", -1L) else -1L
    }

    /**
     * 按名字/相册名找。
     *
     * 她可能说「那张花」「昨天的截图」，这里只按**文件名和相册名**匹配 ——
     * 按内容找要靠她自己看图，不在这层。
     */
    fun search(context: Context, query: String, limit: Int = 10): JSONArray {
        val out = JSONArray()
        lastQueryFailed = false
        val q = query.trim()
        if (q.isEmpty()) return out

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        val sel = "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ? OR " +
            "${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$q%", "%$q%")

        try {
            val qArgs = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, sel)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC")
                putInt(ContentResolver.QUERY_ARG_LIMIT, limit.coerceIn(1, MAX_LIMIT))
            }
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection, qArgs, null
            )?.use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("id", c.getLong(0))
                        put("name", c.getString(1) ?: "")
                        put("added_at", c.getLong(2) * 1000)
                        put("album", c.getString(3) ?: "")
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "搜相册失败: ${e.javaClass.simpleName} ${e.message}")
            lastQueryFailed = true
        }
        return out
    }

    /** 相册里一共有多少张 —— 她问「我拍了多少张」时不必把全部拉下来。 */
    fun count(context: Context): Int = try {
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Images.Media._ID), null, null, null
        )?.use { c: Cursor -> c.count } ?: 0
    } catch (e: Exception) {
        Log.w(TAG, "数相册失败: ${e.javaClass.simpleName}")
        -1
    }
}
