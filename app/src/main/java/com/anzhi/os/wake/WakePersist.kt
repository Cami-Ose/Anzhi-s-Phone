package com.anzhi.os.wake

/* ---- 持久化：SQLite key-value（自 AnzhiWakeManager） ---- */

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.anzhi.os.applyWalPragmas

private const val TAG = "AnzhiWakeManager"

private const val DB_NAME = "anzhi_wake.db"
private const val DB_VERSION = 2

private const val INFO_BOARD_DDL = """
    CREATE TABLE IF NOT EXISTS info_board (
        id          INTEGER PRIMARY KEY AUTOINCREMENT,
        kind        TEXT NOT NULL,
        code        TEXT NOT NULL,
        keyword     TEXT,
        courier     TEXT,
        station     TEXT,
        note        TEXT,
        raw         TEXT,
        event_at    INTEGER NOT NULL,
        expire_at   INTEGER NOT NULL,
        used        INTEGER NOT NULL DEFAULT 0,
        relayed     INTEGER NOT NULL DEFAULT 0,
        sensitive   INTEGER NOT NULL DEFAULT 0
    )
"""
private const val INFO_BOARD_INDEX =
    "CREATE UNIQUE INDEX IF NOT EXISTS idx_info_board ON info_board(kind, code, event_at)"

/**
 * 唤醒状态数据库。
 *
 * 只有一张 key-value 表 `wake_state`，外加信息板 `info_board`。
 */
internal class WakeDbHelper(context: Context) : SQLiteOpenHelper(
    context, DB_NAME, null, DB_VERSION,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE wake_state (
                key   TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """,
        )
        db.execSQL(INFO_BOARD_DDL)
        db.execSQL(INFO_BOARD_INDEX)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(INFO_BOARD_DDL)
            db.execSQL(INFO_BOARD_INDEX)
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.applyWalPragmas(TAG)
    }
}

/**
 * 落盘一个 key（INSERT OR REPLACE）。
 *
 * @return 是否真的写进去了
 */
internal fun WakeDbHelper.persist(key: String, value: String): Boolean = try {
    val values = ContentValues().apply {
        put("key", key)
        put("value", value)
    }
    val rowId = writableDatabase.insertWithOnConflict(
        "wake_state", null, values, SQLiteDatabase.CONFLICT_REPLACE,
    )
    if (rowId == -1L) {
        Log.e(TAG, "持久化没写进去: $key（insert 返回 -1）")
        false
    } else {
        true
    }
} catch (e: Exception) {
    Log.w(TAG, "持久化失败: $key — ${e.message}")
    false
}

/**
 * 一组键一起写，全成或全不成。
 *
 * 半套写进去比不写更糟：状态之间互相印证的字段会自相矛盾。
 */
internal fun WakeDbHelper.persistAll(pairs: List<Pair<String, String>>): Boolean {
    val db = try {
        writableDatabase
    } catch (e: Exception) {
        Log.w(TAG, "持久化失败（打不开库）: ${pairs.joinToString(",") { it.first }} — ${e.message}")
        return false
    }
    db.beginTransaction()
    return try {
        val failed = mutableListOf<String>()
        pairs.forEach { (k, v) ->
            val values = ContentValues().apply {
                put("key", k)
                put("value", v)
            }
            val rowId = db.insertWithOnConflict(
                "wake_state", null, values, SQLiteDatabase.CONFLICT_REPLACE,
            )
            if (rowId == -1L) failed.add(k)
        }
        if (failed.isEmpty()) {
            db.setTransactionSuccessful()
            true
        } else {
            Log.e(TAG, "一组键没全写进去，整组回滚: 没写的 ${failed.joinToString(",")}")
            false
        }
    } catch (e: Exception) {
        Log.w(TAG, "一组键写入失败，整组回滚: ${pairs.joinToString(",") { it.first }} — ${e.message}")
        false
    } finally {
        runCatching { db.endTransaction() }
    }
}

/** 读 key 对应的 value，不存在返回 [default]。 */
internal fun WakeDbHelper.get(key: String, default: String): String = try {
    val cursor = readableDatabase.rawQuery(
        "SELECT value FROM wake_state WHERE key = ?",
        arrayOf(key),
    )
    cursor.use { c -> if (c.moveToFirst()) c.getString(0) else default }
} catch (e: Exception) {
    Log.w(TAG, "读取状态失败: $key — ${e.message}")
    default
}
