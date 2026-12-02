package com.anzhi.os.dashboard

import android.content.Context
import android.provider.CalendarContract
import android.util.Log
import com.anzhi.os.VpsConfig
import com.anzhi.os.ui.dashboard.CalendarEvent
import com.anzhi.os.ui.dashboard.TodoItem
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 仪表盘的两个数据源：安知的记事板、本机日历。
 *
 * 两个都**读不到就返回空**，不编占位条目 —— 空列表在 UI 上显示「还没接上」，
 * 编一条假的比空着更坏。
 */
object DashboardFeeds {

    private const val TAG = "DashboardFeeds"

    /**
     * 记事板：云端那份 + 本机还没递上去的那几条。
     *
     * `note` 动作落在本机库（离线也记得住），云端记事板是她自己/她让安知记的那份。
     * 只读云端的话，本机刚记的便签在她眼前一直不出现 —— 所以她看到的是两边合起来的。
     */
    fun fetchNotepad(context: Context, timeoutMs: Int = 8_000): List<TodoItem> {
        val cloud = fetchCloudNotepad(context, timeoutMs)
        val local = readLocalNotes(context, cloud)
        return cloud + local
    }

    /** 本机便签里云端还没有的那些（按文字判重，云端为准）。 */
    private fun readLocalNotes(context: Context, cloud: List<TodoItem>): List<TodoItem> {
        val seen = cloud.map { it.text.trim() }.toHashSet()
        val notes = try {
            com.anzhi.os.action.AnzhiLocalStore.of(context).recentNotes(20)
        } catch (e: Exception) {
            Log.w(TAG, "本机便签没读到: ${e.javaClass.simpleName} ${e.message}")
            return emptyList()
        }
        val out = ArrayList<TodoItem>()
        for (i in 0 until notes.length()) {
            val o = notes.optJSONObject(i) ?: continue
            val text = o.optString("text").trim()
            if (text.isEmpty() || !seen.add(text)) continue
            out.add(
                TodoItem(
                    id = "local_${o.optLong("id")}",
                    text = text,
                    done = false,
                    priority = "normal",
                )
            )
        }
        return out
    }

    /** 云端记事板（`GET /api/brain/notepad` → brain 的 `notepad.json`）。 */
    private fun fetchCloudNotepad(context: Context, timeoutMs: Int): List<TodoItem> {
        val base = VpsConfig.apiUrl(context)
        val token = VpsConfig.apiToken(context)
        if (base.isBlank() || token.isBlank()) {
            Log.d(TAG, "记事板没读：网关地址或令牌为空")
            return emptyList()
        }

        var conn: HttpURLConnection? = null
        return try {
            val url = URL("${base.trimEnd('/')}/api/brain/notepad")
            val c = url.openConnection() as HttpURLConnection
            conn = c
            c.apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("X-Anzhi-Token", token)
            }
            if (c.responseCode != 200) {
                Log.w(TAG, "记事板没读：HTTP ${c.responseCode}")
                return emptyList()
            }
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseNotepad(body)
        } catch (e: Exception) {
            Log.w(TAG, "记事板没读：${e.javaClass.simpleName} ${e.message}")
            emptyList()
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 记事板 JSON → 待办条目。
     *
     * brain 那边 open 已经排好档位（must→want→normal，同档新→旧），这里**不再重排**：
     * 两处各排一次，哪天规则改了就会变成两套顺序。
     */
    internal fun parseNotepad(body: String): List<TodoItem> {
        val items = try {
            JSONObject(body).optJSONArray("items")
        } catch (e: Exception) {
            Log.w(TAG, "记事板回的不是 JSON 对象：${e.javaClass.simpleName}")
            null
        } ?: return emptyList()

        val out = ArrayList<TodoItem>(items.length())
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i) ?: continue
            val title = o.optString("title").trim()
            if (title.isEmpty()) continue
            out.add(
                TodoItem(
                    id = o.optString("id").ifBlank { "n_$i" },
                    text = title,
                    done = o.optBoolean("done", false),
                    priority = o.optString("priority").ifBlank { "normal" },
                )
            )
        }
        return out
    }

    /**
     * 本机日历未来 [hoursAhead] 小时内的日程。
     *
     * 只读 `CalendarContract.Instances`，不碰账户、不写。缺 READ_CALENDAR 时
     * 直接返回空（系统签名下正常是自动授予的，读不到就说明这台机没这个口子）。
     */
    fun readCalendar(context: Context, hoursAhead: Int = 72, limit: Int = 12): List<CalendarEvent> {
        val now = System.currentTimeMillis()
        val until = now + hoursAhead * 3600_000L
        val out = ArrayList<CalendarEvent>()

        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(now.toString())
            .appendPath(until.toString())
            .build()

        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
        )

        try {
            context.contentResolver.query(
                uri, projection, null, null, CalendarContract.Instances.BEGIN + " ASC"
            )?.use { c ->
                while (c.moveToNext() && out.size < limit) {
                    val title = c.getString(1)?.trim().orEmpty()
                    if (title.isEmpty()) continue
                    out.add(
                        CalendarEvent(
                            id = c.getLong(0).toString(),
                            title = title,
                            startTime = c.getLong(2),
                            endTime = c.getLong(3),
                            allDay = c.getInt(4) == 1,
                            location = c.getString(5).orEmpty(),
                        )
                    )
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "日历没读：缺 READ_CALENDAR（${e.message}）")
            return emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "日历没读：${e.javaClass.simpleName} ${e.message}")
            return emptyList()
        }

        Log.i(TAG, "日历读到 ${out.size} 条（未来 ${hoursAhead}h）")
        return out
    }

    /**
     * 给唤醒上下文用的那一份：`[(标题, "15:00")]`。
     *
     * 只带未来 3 小时内的 —— `buildWakeContext` 那个参数本来就叫「即将到来」，
     * 把后天的日程塞进去只会让她每次都提一句「你后天有个会」。
     */
    fun upcomingForWake(context: Context, hoursAhead: Int = 3, limit: Int = 5): List<Pair<String, String>> {
        val events = readCalendar(context, hoursAhead = hoursAhead, limit = limit)
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
        return events.map { ev ->
            val time = if (ev.allDay) "全天" else fmt.format(java.util.Date(ev.startTime))
            ev.title to time
        }
    }
}
