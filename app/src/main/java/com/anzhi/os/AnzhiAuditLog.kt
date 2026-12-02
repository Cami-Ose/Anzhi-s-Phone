package com.anzhi.os

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

/** 审计日志——"安知你今天做了什么？ */
class AnzhiAuditLog(context: Context) : SQLiteOpenHelper(
    context, "anzhi_audit.db", null, DB_VERSION
) {
    companion object {
        private const val TAG = "AnzhiAuditLog"
        /** 升版本时改这里，并同步补 [onUpgrade] */
        private const val DB_VERSION = 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE audit_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp INTEGER NOT NULL,
                action_type TEXT NOT NULL,
                payload TEXT,
                result TEXT,
                app_in_foreground TEXT
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.applyWalPragmas(TAG)
    }

    /** 记一条。 */
    fun log(actionType: String, payload: String = "", result: String = "") {
        try {
            val db = writableDatabase
            val values = ContentValues().apply {
                put("timestamp", System.currentTimeMillis())
                put("action_type", actionType)
                put("payload", payload)
                put("result", result)
            }

            val rowId = db.insert("audit_log", null, values)
            if (rowId == -1L) {
                Log.w(TAG, "审计日志没写进去（$actionType）：insert 返回 -1")
            }
        } catch (e: Exception) {
            Log.w(TAG, "审计日志写入失败（$actionType）: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun getRecent(limit: Int = 50): List<Map<String, String>> {
        val db = readableDatabase
        val result = mutableListOf<Map<String, String>>()

        db.rawQuery(
            "SELECT * FROM audit_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(mapOf(
                    "time" to cursor.getLong(cursor.getColumnIndexOrThrow("timestamp")).toString(),
                    "action" to cursor.getString(cursor.getColumnIndexOrThrow("action_type")),
                    "payload" to cursor.getString(cursor.getColumnIndexOrThrow("payload")),
                    "result" to cursor.getString(cursor.getColumnIndexOrThrow("result"))
                ))
            }
        }
        return result
    }

    /**
     * 按天取审计记录，给 `back` 记录页用。
     *
     * `dayStart` 是当天 00:00 的毫秒时间戳（调用方算，这里不碰时区）。
     * 返回的每条带 `action` / `payload` / `result` / `ts`，**按时间正序**
     * ——记录页是"从头读一遍她今天做了什么"，倒序读起来是反的。
     */
    fun getDay(dayStart: Long): List<Map<String, String>> {
        val out = mutableListOf<Map<String, String>>()
        try {
            readableDatabase.rawQuery(
                "SELECT timestamp, action_type, payload, result FROM audit_log " +
                    "WHERE timestamp >= ? ORDER BY timestamp ASC",
                arrayOf(dayStart.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(mapOf(
                        "ts" to c.getLong(0).toString(),
                        "action" to c.getString(1),
                        "payload" to (c.getString(2) ?: ""),
                        "result" to (c.getString(3) ?: "")
                    ))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "按天读审计失败: ${e.javaClass.simpleName}: ${e.message}")
        }
        return out
    }

    /** 某天之后一共有多少条（决定要不要上行，空的一天不递）。 */
    fun countSince(dayStart: Long): Int = try {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM audit_log WHERE timestamp >= ?",
            arrayOf(dayStart.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    } catch (e: Exception) {
        Log.w(TAG, "数审计条数失败: ${e.message}")
        0
    }
}
