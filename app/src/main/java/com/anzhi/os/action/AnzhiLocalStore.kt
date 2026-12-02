package com.anzhi.os.action

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.anzhi.os.applyWalPragmas
import org.json.JSONArray
import org.json.JSONObject

/**
 * 手机侧的那点本地存储：便签 / 心情 / 例程 / 记忆条目。
 *
 * 这四个原来在 `ActionExecutor` 里全是**诚实失败的空壳** ——
 * 「手机侧没有便签存储」「手机侧没有心情存储」……
 * 问题是这四个都不需要设备：它们只是「往本机数据库写一行」。
 * 而她说了 note，手机什么也没留下 —— 那不是能力不够，是没写。
 *
 * ⚠️ 这里的记忆只是**本机的一份**，不是安知的记忆库（那个在 VPS）。
 * `remember` 走这里记下的是「她在手机上说过要记住的事」，
 * 真进记忆库还得递上去 —— 那条路见 [pushPending]。
 */
class AnzhiLocalStore(context: Context) : SQLiteOpenHelper(
    context, "anzhi_local.db", null, DB_VERSION
) {
    companion object {
        private const val TAG = "AnzhiLocalStore"
        private const val DB_VERSION = 2

        @Volatile
        private var instance: AnzhiLocalStore? = null

        fun of(context: Context): AnzhiLocalStore =
            instance ?: synchronized(this) {
                instance ?: AnzhiLocalStore(context.applicationContext).also { instance = it }
            }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE notes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                text TEXT NOT NULL,
                pushed INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE moods (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                score INTEGER NOT NULL,
                label TEXT NOT NULL,
                note TEXT
            )
        """)
        db.execSQL("""
            CREATE TABLE routines (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                name TEXT NOT NULL,
                icon TEXT,
                instruction TEXT,
                schedule_type TEXT,
                schedule_time TEXT,
                schedule_repeat TEXT,
                schedule_interval INTEGER,
                schedule_location TEXT
            )
        """)
        db.execSQL("""
            CREATE TABLE remembers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                created_at INTEGER NOT NULL,
                key TEXT NOT NULL,
                value TEXT NOT NULL,
                category TEXT,
                pushed INTEGER NOT NULL DEFAULT 0
            )
        """)
        // 同一条便签别存两遍 —— 她说一次就够
        db.execSQL("CREATE INDEX idx_notes_text ON notes(text)")
        db.execSQL("CREATE INDEX idx_remembers_key ON remembers(key)")

        db.execSQL("""
            CREATE TABLE track_points (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at INTEGER NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                speed_kmh REAL,
                pushed INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("CREATE INDEX idx_track_at ON track_points(at)")
        db.execSQL("CREATE INDEX idx_track_pushed ON track_points(pushed)")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {
        // 老机器上那四张表已经有了、不会再走 onCreate，新表得在这儿补
        if (old < 2) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS track_points (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    at INTEGER NOT NULL,
                    lat REAL NOT NULL,
                    lng REAL NOT NULL,
                    speed_kmh REAL,
                    pushed INTEGER NOT NULL DEFAULT 0
                )
            """)
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_track_at ON track_points(at)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_track_pushed ON track_points(pushed)")
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.applyWalPragmas(TAG)
    }

    // ── 便签 ──

    /** @return 新行的 id；-1 表示没写进去 */
    fun addNote(text: String): Long {
        val t = text.trim()
        if (t.isEmpty()) return -1L
        return try {
            writableDatabase.insert("notes", null, ContentValues().apply {
                put("created_at", System.currentTimeMillis())
                put("text", t)
                put("pushed", 0)
            })
        } catch (e: Exception) {
            Log.w(TAG, "便签没写进去: ${e.javaClass.simpleName}")
            -1L
        }
    }

    fun recentNotes(limit: Int = 20): JSONArray {
        val out = JSONArray()
        try {
            readableDatabase.query(
                "notes", arrayOf("id", "created_at", "text"),
                null, null, null, null, "created_at DESC, id DESC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("id", c.getLong(0))
                        put("at", c.getLong(1))
                        put("text", c.getString(2))
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "读便签失败: ${e.javaClass.simpleName}")
        }
        return out
    }

    // ── 心情 ──

    fun logMood(score: Int, label: String, note: String): Boolean = try {
        writableDatabase.insert("moods", null, ContentValues().apply {
            put("created_at", System.currentTimeMillis())
            put("score", score.coerceIn(0, 10))
            put("label", label.trim())
            put("note", note.trim())
        }) != -1L
    } catch (e: Exception) {
        Log.w(TAG, "心情没记上: ${e.javaClass.simpleName}")
        false
    }

    /** 最近这条心情 —— 唤醒上下文里要用。 */
    fun latestMood(): JSONObject? = try {
        // ⚠️ 排序要带 id：同一毫秒内记两条时 created_at 相同，
        // 光按时间排取到哪条是随机的 —— 拿 sqlite3 实跑才发现这个
        readableDatabase.query(
            "moods", arrayOf("created_at", "score", "label", "note"),
            null, null, null, null, "created_at DESC, id DESC", "1"
        ).use { c ->
            if (c.moveToNext()) JSONObject().apply {
                put("at", c.getLong(0))
                put("score", c.getInt(1))
                put("label", c.getString(2))
                put("note", c.getString(3) ?: "")
            } else null
        }
    } catch (e: Exception) {
        Log.w(TAG, "读心情失败: ${e.javaClass.simpleName}")
        null
    }

    // ── 例程 ──

    fun saveRoutine(
        name: String,
        icon: String,
        instruction: String?,
        scheduleType: String?,
        scheduleTime: String?,
        scheduleRepeat: String?,
        scheduleInterval: Int?,
        scheduleLocation: String?,
    ): Long {
        val n = name.trim()
        if (n.isEmpty()) return -1L
        return try {
            val db = writableDatabase
            // 同名例程覆盖，不堆重复的
            db.delete("routines", "name = ?", arrayOf(n))
            db.insert("routines", null, ContentValues().apply {
                put("created_at", System.currentTimeMillis())
                put("name", n)
                put("icon", icon)
                put("instruction", instruction)
                put("schedule_type", scheduleType)
                put("schedule_time", scheduleTime)
                put("schedule_repeat", scheduleRepeat)
                put("schedule_interval", scheduleInterval)
                put("schedule_location", scheduleLocation)
            })
        } catch (e: Exception) {
            Log.w(TAG, "例程没存上: ${e.javaClass.simpleName}")
            -1L
        }
    }

    fun listRoutines(): JSONArray {
        val out = JSONArray()
        try {
            readableDatabase.query(
                "routines",
                arrayOf("name", "icon", "instruction", "schedule_type", "schedule_time"),
                null, null, null, null, "created_at DESC, id DESC"
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("name", c.getString(0))
                        put("icon", c.getString(1) ?: "")
                        put("instruction", c.getString(2) ?: "")
                        put("schedule_type", c.getString(3) ?: "")
                        put("schedule_time", c.getString(4) ?: "")
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "读例程失败: ${e.javaClass.simpleName}")
        }
        return out
    }

    // ── 记忆条目 ──

    /**
     * @return 新行 id；同 key 已有就覆盖（她说「记住我在吃药」改了内容，
     *         应该是改那条，不是多一条）
     */
    fun remember(key: String, value: String, category: String): Long {
        val k = key.trim()
        val v = value.trim()
        if (k.isEmpty() || v.isEmpty()) return -1L
        return try {
            val db = writableDatabase
            db.delete("remembers", "key = ?", arrayOf(k))
            db.insert("remembers", null, ContentValues().apply {
                put("created_at", System.currentTimeMillis())
                put("key", k)
                put("value", v)
                put("category", category)
                put("pushed", 0)
            })
        } catch (e: Exception) {
            Log.w(TAG, "记忆没存上: ${e.javaClass.simpleName}")
            -1L
        }
    }

    fun lookupRemember(key: String): String? = try {
        readableDatabase.query(
            "remembers", arrayOf("value"), "key = ?", arrayOf(key.trim()),
            null, null, "created_at DESC, id DESC", "1"
        ).use { c -> if (c.moveToNext()) c.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    /** 还没递上云的（便签和记忆）。 */
    fun pendingPush(limit: Int = 50): JSONArray {
        val out = JSONArray()
        try {
            readableDatabase.query(
                "notes", arrayOf("id", "created_at", "text"),
                "pushed = 0", null, null, null, "created_at ASC, id ASC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("kind", "note")
                        put("id", c.getLong(0))
                        put("at", c.getLong(1))
                        put("text", c.getString(2))
                    })
                }
            }
            readableDatabase.query(
                "remembers", arrayOf("id", "created_at", "key", "value", "category"),
                "pushed = 0", null, null, null, "created_at ASC, id ASC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("kind", "remember")
                        put("id", c.getLong(0))
                        put("at", c.getLong(1))
                        put("key", c.getString(2))
                        put("value", c.getString(3))
                        put("category", c.getString(4) ?: "")
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "读待递失败: ${e.javaClass.simpleName}")
        }
        return out
    }

    /** 递成功了才标 pushed —— 没递成下次还带。 */
    fun markPushed(kind: String, id: Long) {
        val table = when (kind) {
            "note" -> "notes"
            "remember" -> "remembers"
            "track" -> "track_points"
            else -> return
        }
        try {
            writableDatabase.update(table, ContentValues().apply { put("pushed", 1) },
                "id = ?", arrayOf(id.toString()))
        } catch (e: Exception) {
            Log.w(TAG, "标已递失败: ${e.javaClass.simpleName}")
        }
    }

    // ── 轨迹点 ──

    /**
     * 落一个轨迹点。
     *
     * 坐标不合法直接丢 —— 脏点进库会让地图画歪，递上去还污染 VPS 那份。
     *
     * @return 新行的 id；-1 表示没写进去
     */
    fun addTrackPoint(atMs: Long, lat: Double, lng: Double, speedKmh: Double?): Long {
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) {
            Log.w(TAG, "坐标离谱不收: $lat,$lng")
            return -1L
        }
        return try {
            writableDatabase.insert("track_points", null, ContentValues().apply {
                put("at", atMs)
                put("lat", lat)
                put("lng", lng)
                if (speedKmh != null) put("speed_kmh", speedKmh) else putNull("speed_kmh")
                put("pushed", 0)
            })
        } catch (e: Exception) {
            Log.w(TAG, "轨迹点没写进去: ${e.javaClass.simpleName}")
            -1L
        }
    }

    /** 最近的点，新的在前。`t` 给的是**秒**（网关那边认秒）。 */
    fun recentTrackPoints(limit: Int = 200): JSONArray {
        val out = JSONArray()
        try {
            readableDatabase.query(
                "track_points", null, null, null, null, null,
                "at DESC", limit.coerceIn(1, 1000).toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(JSONObject().apply {
                        put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                        put("t", c.getLong(c.getColumnIndexOrThrow("at")) / 1000)
                        put("lat", c.getDouble(c.getColumnIndexOrThrow("lat")))
                        put("lng", c.getDouble(c.getColumnIndexOrThrow("lng")))
                        if (!c.isNull(c.getColumnIndexOrThrow("speed_kmh"))) {
                            put("speed_kmh", c.getDouble(c.getColumnIndexOrThrow("speed_kmh")))
                        }
                    })
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "查轨迹点失败: ${e.javaClass.simpleName}")
        }
        return out
    }

    /** 还没递上去的点，老的在先（递的时候按时间顺序）。 */
    fun pendingTrackPoints(limit: Int = 500): List<Triple<Long, Double, Double>> {
        val out = mutableListOf<Triple<Long, Double, Double>>()
        try {
            readableDatabase.query(
                "track_points", arrayOf("id", "lat", "lng"),
                "pushed = 0", null, null, null, "at ASC", limit.toString()
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(Triple(
                        c.getLong(c.getColumnIndexOrThrow("id")),
                        c.getDouble(c.getColumnIndexOrThrow("lat")),
                        c.getDouble(c.getColumnIndexOrThrow("lng")),
                    ))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "查未递轨迹点失败: ${e.javaClass.simpleName}")
        }
        return out
    }

    /**
     * 清掉旧的已递点。
     *
     * 本机只是缓冲，不是第二份档案 —— 攒着不留。
     *
     * @return 删了几行
     */
    fun prunePushedTrack(olderThanMs: Long = 7L * 24 * 3600 * 1000): Int {
        val before = System.currentTimeMillis() - olderThanMs
        return try {
            writableDatabase.delete("track_points", "pushed = 1 AND at < ?",
                arrayOf(before.toString()))
        } catch (e: Exception) {
            Log.w(TAG, "清旧轨迹点失败: ${e.javaClass.simpleName}")
            0
        }
    }
}
