package com.anzhi.os.wake

/* ---- 信息板：取件码/验证码/快递的摄入与清理（自 AnzhiWakeManager） ---- */

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.anzhi.os.PickupParser

private const val TAG = "AnzhiWakeManager"

/** 验证码只在本机活这么久；快递/取件码按条目自己带的过期时间。 */
internal const val VERIFY_TTL_MS = 10 * 60 * 1000L

/** 没有明确过期时间的取件码：到站后留 24 小时。 */
internal const val PICKUP_TTL_MS = 24 * 3600 * 1000L

private const val TABLE = "info_board"

/**
 * 信息板入板的全部逻辑，只认一个 db 句柄。
 *
 * 实例路径与静态兜底路径共用这一份 —— 取件码来自服务号/购物 App，
 * 恰恰在 ManagerService 被低内存杀掉之后最容易漏掉。
 *
 * ⚠️ 先解析、解析不出东西就直接返回，不碰数据库 —— 调用方是通知助手，
 * 每一条通知都会进来一次，不能每条都开库扫一遍过期行。
 */
internal fun ingestBoardInto(dbLazy: () -> SQLiteDatabase, body: String, eventTime: Long) {
    // 验证码：先判，因为「验证码 837291」里也可能出现"取件"字样
    val verifyCode = PickupParser.parseVerifyCode(body)
    val items = PickupParser.parse(body, eventTime).filter { it.code.isNotEmpty() }
    if (verifyCode == null && items.isEmpty()) return

    val db = dbLazy()

    if (verifyCode != null) {
        insertBoardRow(
            db,
            kind = "verify",
            code = verifyCode,
            keyword = "验证码",
            courier = null,
            station = null,
            note = null,
            raw = null,
            eventTime = eventTime,
            expireAt = eventTime + VERIFY_TTL_MS,
            sensitive = true,
        )
        Log.i(TAG, "信息板：验证码入板（只留本机 ${VERIFY_TTL_MS / 60_000} 分钟，正文不入日志）")
    }

    items.forEach { item ->
        insertBoardRow(
            db,
            kind = "pickup",
            code = item.code,
            keyword = item.keyword,
            courier = item.courier,
            station = item.station,
            note = item.note,
            raw = item.rawText,
            eventTime = eventTime,
            expireAt = item.expireAt ?: (eventTime + PICKUP_TTL_MS),
            sensitive = false,
        )
    }
    if (items.isNotEmpty()) {
        Log.i(TAG, "信息板：取件类入板 ${items.size} 条")
    }

    purgeExpiredBoard(db)
}

private fun insertBoardRow(
    db: SQLiteDatabase,
    kind: String,
    code: String,
    keyword: String?,
    courier: String?,
    station: String?,
    note: String?,
    raw: String?,
    eventTime: Long,
    expireAt: Long,
    sensitive: Boolean,
) {
    val values = ContentValues().apply {
        put("kind", kind)
        put("code", code)
        put("keyword", keyword)
        put("courier", courier)
        put("station", station)
        put("note", note)
        put("raw", raw)
        put("event_at", eventTime)
        put("expire_at", expireAt)
        put("used", 0)
        put("relayed", 0)
        put("sensitive", if (sensitive) 1 else 0)
    }
    val rowId = db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE)
    if (rowId == -1L) {
        Log.d(TAG, "信息板：这条已有（$kind/${code.take(2)}**）⇒ 不重复入板")
    }
}

/** 清掉过期的。验证码那条到点就该消失，不留历史。 */
internal fun purgeExpiredBoard(db: SQLiteDatabase) {
    val n = db.delete(TABLE, "expire_at <= ?", arrayOf(System.currentTimeMillis().toString()))
    if (n > 0) Log.i(TAG, "信息板：清掉过期条目 $n 条")
}
