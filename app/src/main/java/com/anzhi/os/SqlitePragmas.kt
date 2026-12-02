package com.anzhi.os

import android.database.sqlite.SQLiteDatabase
import android.util.Log

/** `onConfigure` 里那两条 PRAGMA 的共用实现。 */
internal fun SQLiteDatabase.applyWalPragmas(tag: String) {
    val mode = try {
        rawQuery("PRAGMA journal_mode=WAL", null).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (e: Exception) {
        Log.w(tag, "设 journal_mode 抛了: ${e.javaClass.simpleName} ${e.message}")
        null
    }
    if (!mode.equals("wal", ignoreCase = true)) {
        Log.w(tag, "journal_mode 没切成 WAL（实际=${mode ?: "查不到"}）⇒ 并发读写可能撞 SQLITE_BUSY")
    }
    runCatching { rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() } }
}
