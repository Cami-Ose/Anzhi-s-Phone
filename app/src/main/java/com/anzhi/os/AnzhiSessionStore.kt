package com.anzhi.os

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** 安知会话持久化存储。 */

data class StoredMessage(
    val id: Long,
    val sessionId: String,
    val role: String,        
    val content: String,
    val toolName: String? = null,
    val toolArgsJson: String? = null,
    val toolResultJson: String? = null,
    val timestamp: Long = System.currentTimeMillis()
)

class AnzhiSessionStore(context: Context) : SQLiteOpenHelper(
    context, "anzhi_sessions.db", null, DB_VERSION
) {
    companion object {
        private const val TAG = "AnzhiSessionStore"

        /** 升版本时改这里，并同步补 [onUpgrade] */
        private const val DB_VERSION = 1

        /** 工具统计行挂的锚点会话（tool_calls.session_id 有外键，必须真实存在） */
        private const val STATS_SESSION_ID = "_stats_"

        // ── 数据类 ──

        data class SessionSummary(
            val sessionId: String,
            val title: String,
            val createdAt: Long,
            val updatedAt: Long,
            val messageCount: Int
        )

        data class ToolStats(
            val toolName: String,
            val callCount: Int,
            val errorCount: Int,
            val totalLatencyMs: Long
        ) {
            fun successRate(): Float =
                if (callCount > 0) (callCount - errorCount).toFloat() / callCount else 1f

            fun avgLatencyMs(): Long =
                if (callCount > 0) totalLatencyMs / callCount else 0
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE sessions (
                session_id TEXT PRIMARY KEY,
                uid INTEGER NOT NULL,
                title TEXT DEFAULT '',
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                tool_name TEXT,
                tool_args_json TEXT,
                tool_result_json TEXT,
                timestamp INTEGER NOT NULL,
                FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE
            )
        """)
        db.execSQL("""
            CREATE INDEX idx_messages_session ON messages(session_id, timestamp)
        """)
        db.execSQL("""
            CREATE TABLE tool_calls (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_id TEXT NOT NULL,
                tool_name TEXT NOT NULL,
                package_name TEXT NOT NULL,
                args_json TEXT,
                result_json TEXT,
                error TEXT,
                latency_ms INTEGER NOT NULL,
                timestamp INTEGER NOT NULL,
                FOREIGN KEY (session_id) REFERENCES sessions(session_id) ON DELETE CASCADE
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {

    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
        db.applyWalPragmas(TAG)
    }

    // ── 会话操作 ──

    /** 创建新会话。 */
    fun createSession(sessionId: String? = null, uid: Int = 0): String {
        val id = sessionId ?: UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val db = writableDatabase
        val values = ContentValues().apply {
            put("session_id", id)
            put("uid", uid)
            put("title", "")
            put("created_at", now)
            put("updated_at", now)
        }

        val rowId = db.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (rowId == -1L) {
            val exists = try {
                db.rawQuery("SELECT 1 FROM sessions WHERE session_id = ?", arrayOf(id))
                    .use { it.moveToFirst() }
            } catch (e: Exception) {
                Log.w(TAG, "查会话是否已存在失败: ${e.javaClass.simpleName} ${e.message}")
                false
            }
            if (!exists) {
                Log.e(TAG, "会话没建出来（$id / uid=$uid）：insert 被忽略且库里查不到")
                return id
            }
            Log.d(TAG, "会话已存在，沿用: $id (uid=$uid)")
            return id
        }
        Log.d(TAG, "创建会话: $id (uid=$uid)")
        return id
    }

    /** 更新会话标题（取用户第一条消息的前 50 个字符） */
    fun updateSessionTitle(sessionId: String, title: String) {
        val db = writableDatabase
        val values = ContentValues().apply {

            put("title", title.takeCodePoints(50))
            put("updated_at", System.currentTimeMillis())
        }

        val rows = db.update("sessions", values, "session_id = ?", arrayOf(sessionId))
        if (rows == 0) {
            Log.w(TAG, "会话标题没更新：session_id=$sessionId 在库里不存在")
        }
    }

    /** 只在标题还空着时写一次（取首句前 50 个码点）。 */
    fun setTitleIfBlank(sessionId: String, candidate: String) {
        if (candidate.isBlank()) return
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("title", candidate.takeCodePoints(50))
                put("updated_at", System.currentTimeMillis())
            }

            val rows = db.update(
                "sessions",
                values,
                "session_id = ? AND (title IS NULL OR title = '')",
                arrayOf(sessionId)
            )
            if (rows == 0) {
                Log.d(TAG, "会话标题没写（session=$sessionId）：要么会话不存在，要么标题已经有字")
            }
        } catch (e: Exception) {
            Log.w(TAG, "写会话标题失败（不影响消息）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 最近一次会话活动的时间戳；库空或读不出来回 null。 */
    fun lastActivityAt(uid: Int = 0): Long? {
        return try {
            readableDatabase.rawQuery(
                "SELECT MAX(updated_at) FROM sessions WHERE uid = ?",
                arrayOf(uid.toString())
            ).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        } catch (e: Exception) {
            Log.w(TAG, "读最近活动时间失败: ${e.javaClass.simpleName} ${e.message}")
            null
        }
    }

    fun listSessions(uid: Int, limit: Int): List<SessionSummary> {
        val db = readableDatabase
        val cursor = db.rawQuery("""
            SELECT s.session_id, s.title, s.created_at, s.updated_at,
                   (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.session_id) AS msg_count
            FROM sessions s
            WHERE s.uid = ?
            ORDER BY s.updated_at DESC
            LIMIT ?
        """, arrayOf(uid.toString(), limit.toString()))
        return cursor.use { c ->
            val result = mutableListOf<SessionSummary>()
            while (c.moveToNext()) {
                result.add(SessionSummary(
                    sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
                    title = c.getString(c.getColumnIndexOrThrow("title")).ifBlank { "新对话" },
                    createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
                    updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at")),
                    messageCount = c.getInt(c.getColumnIndexOrThrow("msg_count"))
                ))
            }
            result
        }
    }

    /** 删除一个会话及其所有消息（消息靠 `ON DELETE CASCADE` 联删）。 */
    fun deleteSession(sessionId: String, uid: Int): Boolean {
        val db = writableDatabase
        val rows = db.delete("sessions", "session_id = ? AND uid = ?", arrayOf(sessionId, uid.toString()))
        return if (rows > 0) {
            Log.i(TAG, "删除会话: $sessionId（连带消息已级联删除）")
            true
        } else {
            Log.w(TAG, "没有删掉任何会话: $sessionId（uid=$uid 下不存在这一行，" +
                "消息也因此没有被级联删除）")
            false
        }
    }

    // ── 消息操作 ──

    /** 添加一条消息；消息与会话时间戳是一次写，不能只成一半 */
    fun addMessage(
        sessionId: String,
        role: String,
        content: String,
        toolName: String? = null,
        toolArgsJson: String? = null,
        toolResultJson: String? = null
    ) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("session_id", sessionId)
            put("role", role)
            put("content", content)
            if (toolName != null) put("tool_name", toolName)
            if (toolArgsJson != null) put("tool_args_json", toolArgsJson)
            if (toolResultJson != null) put("tool_result_json", toolResultJson)
            put("timestamp", System.currentTimeMillis())
        }
        db.beginTransaction()
        try {

            val rowId = db.insert("messages", null, values)
            if (rowId == -1L) {

                val sessionExists = try {
                    db.rawQuery(
                        "SELECT 1 FROM sessions WHERE session_id = ?",
                        arrayOf(sessionId)
                    ).use { it.moveToFirst() }
                } catch (e: Exception) {
                    Log.w(TAG, "查会话是否存在也失败了: ${e.javaClass.simpleName} ${e.message}")
                    null
                }
                if (sessionExists == false) {
                    Log.w(TAG, "消息没写进去（session=$sessionId role=$role）：会话行不存在，" +
                        "被外键挡掉。整个事务回滚")
                } else {
                    Log.w(TAG, "消息没写进去（session=$sessionId role=$role），整个事务回滚")
                }
                return
            }

            val sessionValues = ContentValues().apply {
                put("updated_at", System.currentTimeMillis())
            }
            val touched = db.update("sessions", sessionValues, "session_id = ?", arrayOf(sessionId))
            if (touched == 0) {
                Log.w(TAG, "会话 updated_at 没更新（session=$sessionId）：会话行不存在。" +
                    "消息已写入，但侧栏按更新时间排序会漏掉这条")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun addToolMessage(
        sessionId: String,
        toolName: String,
        argsJson: String,
        resultJson: String
    ) {
        addMessage(sessionId, "tool", "调用 $toolName",
            toolName = toolName,
            toolArgsJson = argsJson,
            toolResultJson = resultJson
        )
    }

    /** 获取会话历史消息（取**最近** limit 条，按时间正序返回） */
    fun getSessionHistory(sessionId: String, limit: Int = 100): List<StoredMessage> {
        val db = readableDatabase

        val cursor = db.rawQuery("""
            SELECT id, session_id, role, content, tool_name, tool_args_json, tool_result_json, timestamp
            FROM (
                SELECT id, session_id, role, content, tool_name, tool_args_json, tool_result_json, timestamp
                FROM messages
                WHERE session_id = ?
                ORDER BY timestamp DESC, id DESC
                LIMIT ?
            ) ORDER BY timestamp ASC, id ASC
        """, arrayOf(sessionId, limit.toString()))
        return cursor.use { c ->
            val result = mutableListOf<StoredMessage>()
            while (c.moveToNext()) {
                result.add(cursorToMessage(c))
            }
            result
        }
    }

    fun getSessionHistoryJson(sessionId: String, limit: Int = 100): JSONArray {
        val arr = JSONArray()
        for (m in getSessionHistory(sessionId, limit)) {
            val obj = JSONObject().apply {
                put("role", m.role)
                put("content", m.content)
            }
            if (m.toolName != null) {
                obj.put("toolName", m.toolName)
                obj.put("toolArgs", m.toolArgsJson ?: "")
                obj.put("toolResult", m.toolResultJson ?: "")
            }
            arr.put(obj)
        }
        return arr
    }

    // ── 工具调用统计 ──

    /** 统计行挂在一个固定的 `_stats_` 会话下。 */
    private fun ensureStatsSession(db: SQLiteDatabase): Boolean {
        val values = ContentValues().apply {
            put("session_id", STATS_SESSION_ID)

            put("uid", -1)
            put("title", "")
            put("created_at", 0L)
            put("updated_at", 0L)
        }

        val rowId = db.insertWithOnConflict("sessions", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        if (rowId == -1L) {
            return try {
                db.rawQuery("SELECT 1 FROM sessions WHERE session_id = ?", arrayOf(STATS_SESSION_ID))
                    .use { it.moveToFirst() }
            } catch (e: Exception) {
                Log.w(TAG, "查 _stats_ 锚点会话失败: ${e.javaClass.simpleName} ${e.message}")
                false
            }
        }
        return true
    }

    fun recordToolSuccess(toolName: String, packageName: String, latencyMs: Long) {
        val db = writableDatabase
        val anchorOk = ensureStatsSession(db)
        val values = ContentValues().apply {
            put("session_id", STATS_SESSION_ID)
            put("tool_name", toolName)
            put("package_name", packageName)
            put("latency_ms", latencyMs)
            put("timestamp", System.currentTimeMillis())
        }
        if (db.insert("tool_calls", null, values) == -1L) {
            if (!anchorOk) {
                Log.w(TAG, "工具统计没写进去（$toolName）：_stats_ 锚点会话没建出来，被外键挡掉")
            } else {
                Log.w(TAG, "工具统计没写进去（$toolName）：insert 返回 -1")
            }
        }
    }

    fun recordToolError(toolName: String, packageName: String, error: String) {
        val db = writableDatabase
        val anchorOk = ensureStatsSession(db)
        val values = ContentValues().apply {
            put("session_id", STATS_SESSION_ID)
            put("tool_name", toolName)
            put("package_name", packageName)
            put("error", error)
            put("latency_ms", -1)
            put("timestamp", System.currentTimeMillis())
        }
        if (db.insert("tool_calls", null, values) == -1L) {
            if (!anchorOk) {
                Log.w(TAG, "工具错误统计没写进去（$toolName）：_stats_ 锚点会话没建出来，被外键挡掉")
            } else {
                Log.w(TAG, "工具错误统计没写进去（$toolName）：insert 返回 -1")
            }
        }
    }

    /** 获取某个工具的统计信息。 */
    fun getToolStats(toolName: String): ToolStats? {
        val db = readableDatabase
        val cursor = db.rawQuery("""
            SELECT tool_name, COUNT(*) AS total,
                   SUM(CASE WHEN error IS NOT NULL THEN 1 ELSE 0 END) AS errors,
                   SUM(CASE WHEN latency_ms > 0 THEN latency_ms ELSE 0 END) AS total_latency
            FROM tool_calls
            WHERE tool_name = ? AND session_id = ?
            GROUP BY tool_name
        """, arrayOf(toolName, STATS_SESSION_ID))
        return cursor.use { c ->
            if (c.moveToFirst()) {
                ToolStats(
                    toolName = c.getString(c.getColumnIndexOrThrow("tool_name")),
                    callCount = c.getInt(c.getColumnIndexOrThrow("total")),
                    errorCount = c.getInt(c.getColumnIndexOrThrow("errors")),
                    totalLatencyMs = c.getLong(c.getColumnIndexOrThrow("total_latency"))
                )
            } else null
        }
    }

    // ── 工具方法 ──

    /** 按列名取值：下标写错是静默读错字段，列名写错会抛 */
    private fun cursorToMessage(c: Cursor): StoredMessage = StoredMessage(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        sessionId = c.getString(c.getColumnIndexOrThrow("session_id")),
        role = c.getString(c.getColumnIndexOrThrow("role")),
        content = c.getString(c.getColumnIndexOrThrow("content")),
        toolName = c.getStringOrNull("tool_name"),
        toolArgsJson = c.getStringOrNull("tool_args_json"),
        toolResultJson = c.getStringOrNull("tool_result_json"),
        timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp"))
    )

    private fun Cursor.getStringOrNull(column: String): String? {
        val index = getColumnIndexOrThrow(column)
        return if (isNull(index)) null else getString(index)
    }

    /** 按码点截断（`take(n)` 按 UTF-16 码元数，emoji 会被切出孤立代理） */
    private fun String.takeCodePoints(maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        if (length <= maxCodePoints) return this
        val cpCount = codePointCount(0, length)
        if (cpCount <= maxCodePoints) return this
        return substring(0, offsetByCodePoints(0, maxCodePoints))
    }
}
