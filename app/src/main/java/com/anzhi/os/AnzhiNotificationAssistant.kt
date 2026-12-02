package com.anzhi.os

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Bundle
import android.os.Process
import android.service.notification.Adjustment
import android.service.notification.NotificationAssistantService
import android.service.notification.StatusBarNotification
import android.util.Log

/** 安知通知全权接管 —— Android Notification Assistant（系统级正式角色）。 */
class AnzhiNotificationAssistant : NotificationAssistantService() {

    companion object {
        private const val TAG = "AnzhiNotificationAst"

        /** 硬规则命中的来源标记 */
        private const val SOURCE_HARD_RULE = "hard_rule"

        private const val SOURCE_CACHE = "cache"

        var instance: AnzhiNotificationAssistant? = null
            private set

        // ── 重要度常量 ──
        const val IMPORTANCE_IMPORTANT = "important"
        const val IMPORTANCE_NORMAL = "normal"
        const val IMPORTANCE_SPAM = "spam"

        /** spam 包里这几种类型不吞，放行给缓存/DeepSeek 判 */
        private val SPAM_PASSTHROUGH_HINTS = setOf("auth", "payment", "logistics")
    }

    // ── 核心组件 ──

    private lateinit var cacheDb: NotificationCacheDb
    private lateinit var auditLog: AnzhiAuditLog

    /** 已经处理过的通知实例 —— `key@postTime`。 */
    private val handledKeys = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    private fun markHandled(sbn: StatusBarNotification) {

        if (handledKeys.size > 256) handledKeys.clear()
        handledKeys.add("${sbn.key}@${sbn.postTime}")
    }

    private fun isHandled(sbn: StatusBarNotification): Boolean =
        handledKeys.contains("${sbn.key}@${sbn.postTime}")

    // ── 硬规则（¥0，无 API 成本） ──

    /** 包名 → 重要度 硬映射。 */
    private val hardRulePackages: Map<String, String> = mapOf(
        // ── important：Cami 需要看到 ──
        "com.android.dialer"             to IMPORTANCE_IMPORTANT,
        "com.google.android.dialer"      to IMPORTANCE_IMPORTANT,
        "com.android.incallui"           to IMPORTANCE_IMPORTANT,
        "com.android.mms"                to IMPORTANCE_IMPORTANT,
        "com.google.android.apps.messaging" to IMPORTANCE_IMPORTANT,
        "com.google.android.calendar"    to IMPORTANCE_IMPORTANT,
        "com.android.deskclock"          to IMPORTANCE_IMPORTANT,
        "com.google.android.deskclock"   to IMPORTANCE_IMPORTANT,
        "com.google.android.gm"          to IMPORTANCE_IMPORTANT,

        // ── spam：垃圾推广，直接吞掉 ──
        "com.xunmeng.pinduoduo"          to IMPORTANCE_SPAM,   
        "com.taobao.taobao"              to IMPORTANCE_SPAM,   
        "com.jingdong.app.mall"          to IMPORTANCE_SPAM,   
    )

    // ── Service 生命周期 ──

    override fun onCreate() {
        super.onCreate()
        instance = this
        cacheDb = NotificationCacheDb(this)
        auditLog = AnzhiAuditLog(this)

        Log.i(TAG, "🔔 安知通知全权接管已开启（Notification Assistant）")

        ensureManagerServiceRunning()
    }

    /** 拉起 AnzhiManagerService；已在跑则这次 start 只是空转，不会重建 WakeManager */
    private fun ensureManagerServiceRunning() {
        try {
            startForegroundService(Intent(this, AnzhiManagerService::class.java))
            Log.i(TAG, "已请求拉起 AnzhiManagerService")
        } catch (e: Exception) {
            Log.e(TAG, "拉起 AnzhiManagerService 失败，唤醒链路不会恢复: ${e.message}")
            auditLog.log("manager_service_start_failed", e.message?.take(160) ?: "unknown")
        }
    }

    override fun onDestroy() {
        instance = null
        Log.i(TAG, "安知通知全权接管已关闭")
        super.onDestroy()
    }

    // ── 通知拦截入口 ──

    /** 通知入队时回调（API 33+，Android 13+）。 */
    override fun onNotificationEnqueued(sbn: StatusBarNotification): Adjustment? {
        try {
            // 信息板：不管这条最后是吞是留，先把里面的取件码/验证码抠出来。
            // 放在分类之前 —— 购物 App 的通知会被判 spam 吞掉，而物流/验证码恰恰来自它们。
            feedInfoBoard(sbn)

            val (importance, source) = classifySync(sbn, "enqueued")

            if (importance != null) {
                markHandled(sbn)
                return buildAdjustment(sbn, importance, source)
            }

            return null
        } catch (e: Exception) {
            Log.e(TAG, "onNotificationEnqueued 异常: ${e.message}", e)
            return null
        }
    }

    /** 把通知里的标题+正文喂给信息板解析器。 */
    private fun feedInfoBoard(sbn: StatusBarNotification) {
        try {
            val title = extractNotificationText(sbn, Notification.EXTRA_TITLE)
            val text = extractNotificationText(sbn, Notification.EXTRA_TEXT)
            val big = extractNotificationText(sbn, Notification.EXTRA_BIG_TEXT)
            val combined = listOf(title, text, big)
                .filter { it.isNotBlank() }
                .joinToString(" ")
            if (combined.isBlank()) return
            AnzhiManagerService.feedInfoBoardText(this, combined)
        } catch (e: Exception) {
            Log.w(TAG, "信息板入板失败（通知）: ${e.message}")
        }
    }

    /** 通知已显示时回调（兜底）。 */
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return

        try {

            if (isHandled(sbn)) {
                Log.d(TAG, "[posted] 已在 enqueued 处理过，跳过: ${sbn.key}")
                return
            }

            val (importance, source) = classifySync(sbn, "posted")

            if (importance != null) {
                markHandled(sbn)
                applyManualAdjustment(sbn, importance, source)
            }
        } catch (e: Exception) {
            Log.e(TAG, "onNotificationPosted 异常: ${e.message}", e)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {

        if (sbn != null) handledKeys.remove("${sbn.key}@${sbn.postTime}")
    }

    override fun onNotificationSnoozedUntilContext(
        sbn: StatusBarNotification,
        snoozeCriterionId: String
    ) {

    }

    // ── 三级过滤核心 ──

    /** 同步分类：硬规则 → 缓存。 */
    private fun classifySync(sbn: StatusBarNotification, phase: String): Pair<String?, String> {
        val pkg = sbn.packageName
        val typeHint = extractTypeHint(sbn)

        // ── 第 1 层：硬规则（¥0） ──
        val hardResult = hardRulePackages[pkg]
        if (hardResult != null) {

            if (hardResult == IMPORTANCE_SPAM && typeHint in SPAM_PASSTHROUGH_HINTS) {
                Log.d(TAG, "[$phase] 硬规则跳过（spam 包但类型=$typeHint）: $pkg")
            } else {
                Log.d(TAG, "[$phase] 硬规则命中: $pkg → $hardResult")
                auditLog.log(
                    actionType = "notification_hard_rule",
                    payload = "$pkg|$typeHint",
                    result = hardResult
                )
                return Pair(hardResult, SOURCE_HARD_RULE)
            }
        }

        // ── 第 2 层：缓存（¥0） ──
        val cached = cacheDb.lookup(pkg, typeHint)
        if (cached != null) {
            Log.d(TAG, "[$phase] 缓存命中: $pkg/$typeHint → $cached")
            return Pair(cached, SOURCE_CACHE)
        }

        // ── 缓存未命中：手机不再自己判（R7），留给 VPS 侧分类 ──
        Log.d(TAG, "[$phase] 缓存未命中: $pkg/$typeHint → 手机不判，按原样放行")
        return Pair(null, "")
    }

    // ── 通知调整（adjustNotification） ──

    /** 对已显示的通知手动调整（onNotificationPosted）。 */
    private fun applyManualAdjustment(sbn: StatusBarNotification, importanceLabel: String, source: String) {
        val adjustment = buildAdjustment(sbn, importanceLabel, source) ?: return
        try {
            adjustNotification(adjustment)

            if (importanceToAndroidLevel(importanceLabel) == NotificationManager.IMPORTANCE_NONE) {
                Log.i(TAG, "🗑️ 吞掉: ${sbn.packageName} — ${extractNotificationText(sbn, Notification.EXTRA_TITLE)}")
                try {
                    cancelNotification(sbn.key)
                } catch (_: SecurityException) {

                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "adjustNotification 失败: ${e.message}", e)
        }
    }

    /** 构建 Adjustment 对象（不含 apply 操作），onNotificationEnqueued 直接 r… */
    private fun buildAdjustment(sbn: StatusBarNotification, importanceLabel: String, source: String): Adjustment? {
        val importance = importanceToAndroidLevel(importanceLabel)
        val pkg = sbn.packageName

        if (sbn.notification.flags and Notification.FLAG_FOREGROUND_SERVICE != 0) {
            return null
        }

        try {
            val signals = Bundle().apply {
                putInt(Adjustment.KEY_IMPORTANCE, importance)

                if (importance != NotificationManager.IMPORTANCE_NONE && isSensitiveNotification(sbn)) {
                    putInt(Adjustment.KEY_SENSITIVE_CONTENT, 1)
                }
            }

            val explanation = "安知 · $source"

            val adjustment = Adjustment(pkg, sbn.key, signals, explanation, Process.myUserHandle())

            if (importance == NotificationManager.IMPORTANCE_NONE) {
                Log.i(TAG, "🗑️ 吞掉: $pkg — ${extractNotificationText(sbn, Notification.EXTRA_TITLE)}")
            }

            auditLog.log(
                actionType = "notification_adjust",
                payload = "$pkg → $importanceLabel",
                result = "source=$source"
            )

            return adjustment
        } catch (e: Exception) {
            Log.e(TAG, "构建 Adjustment 失败: ${e.message}", e)
            return null
        }
    }

    /** 将安知重要度标签映射为 Android NotificationManager.IMPORTANCE_* 常量 */
    private fun importanceToAndroidLevel(label: String): Int = when (label) {
        IMPORTANCE_IMPORTANT -> NotificationManager.IMPORTANCE_HIGH
        IMPORTANCE_SPAM     -> NotificationManager.IMPORTANCE_NONE
        else                -> NotificationManager.IMPORTANCE_DEFAULT
    }

    // ── 通知内容提取 ──

    private fun extractNotificationText(sbn: StatusBarNotification, key: String): String {
        return sbn.notification.extras.getCharSequence(key, "")?.toString() ?: ""
    }

    /** 提取通知"类型提示"（type_hint），用作缓存键的一部分。 */
    private fun extractTypeHint(sbn: StatusBarNotification): String {

        val category = sbn.notification.category
        if (!category.isNullOrEmpty() && category != "null") {
            return category  
        }

        val title = extractNotificationText(sbn, Notification.EXTRA_TITLE)
        val text = extractNotificationText(sbn, Notification.EXTRA_TEXT)
        val combined = "$title $text"

        return when {

            combined.contains("验证码") || combined.contains("校验码") ||
            combined.contains("Verification") || combined.contains("verification code") ||
            combined.contains("安全") || combined.contains("登录") -> "auth"

            combined.contains("支付") || combined.contains("转账") || combined.contains("收款") ||
            combined.contains("付款") || combined.contains("到账") || combined.contains("余额") ||
            combined.contains("PayPal") || combined.contains("Alipay") -> "payment"

            combined.contains("促销") || combined.contains("优惠") || combined.contains("折扣") ||
            combined.contains("红包") || combined.contains("满减") || combined.contains("秒杀") ||
            combined.contains("特价") || combined.contains("限时") || combined.contains("立减") ||
            combined.contains("大促") || combined.contains("双11") || combined.contains("618") ||
            combined.contains("SALE") || combined.contains("Sale") -> "promo"

            combined.contains("物流") || combined.contains("快递") || combined.contains("发货") ||
            combined.contains("配送") || combined.contains("签收") || combined.contains("包裹") ||
            combined.contains("订单") -> "logistics"

            combined.contains("直播") || combined.contains("开播") || combined.contains("主播") -> "live"

            combined.contains("赞了") || combined.contains("评论了") || combined.contains("关注了") ||
            combined.contains("提到了你") || combined.contains("@你") || combined.contains("好友") -> "social"

            combined.contains("新闻") || combined.contains("头条") || combined.contains("快讯") ||
            combined.contains("热点") || combined.contains("推送") -> "news"

            combined.contains("更新") || combined.contains("升级") || combined.contains("备份") ||
            combined.contains("同步") || combined.contains("存储") -> "system"

            else -> "general"
        }
    }

    /** 判断是否为敏感通知（金融/验证码/私密消息类）。 */
    private fun isSensitiveNotification(sbn: StatusBarNotification): Boolean {
        val category = sbn.notification.category
        if (category == Notification.CATEGORY_MESSAGE ||
            category == Notification.CATEGORY_EMAIL) return true

        val typeHint = extractTypeHint(sbn)
        return typeHint == "auth" || typeHint == "payment"
    }

    // ── 公开方法（供 AnzhiManagerService 查询/管理） ──

    /** 查询某个 App 的缓存分类。 */
    fun getCachedRulesForPackage(pkg: String): List<Map<String, String>> {
        return cacheDb.getRulesForPackage(pkg)
    }

    /** 清除指定规则。 */
    fun clearRule(pkg: String, typeHint: String): Int = cacheDb.deleteRule(pkg, typeHint)

    /** 手动写入规则。 */
    fun setRule(pkg: String, typeHint: String, importance: String) {
        cacheDb.store(pkg, typeHint, importance)
    }

}

// ── 通知缓存数据库（notification_cache.db） 定义的 schema ──

/** 通知分类缓存 SQLite 数据库。 */
private class NotificationCacheDb(context: Context) : SQLiteOpenHelper(
    context, "notification_cache.db", null, DB_VERSION
) {
    companion object {
        private const val TAG = "NotificationCacheDb"
        /** 升版本时改这里，并同步补 [onUpgrade] */
        private const val DB_VERSION = 1
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE notification_rules (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                package     TEXT NOT NULL,
                type_hint   TEXT NOT NULL,
                importance  TEXT NOT NULL,
                source      TEXT DEFAULT 'deepseek',
                created_at  INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE UNIQUE INDEX idx_notif_rule
            ON notification_rules(package, type_hint)
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {

        if (oldVersion < 2) {

        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.applyWalPragmas(TAG)
    }

    /** 查缓存。 */
    fun lookup(pkg: String, typeHint: String): String? {
        val db = readableDatabase

        return db.rawQuery(
            "SELECT importance FROM notification_rules WHERE package=? AND type_hint=? LIMIT 1",
            arrayOf(pkg, typeHint)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    /** 写入缓存。 */
    fun store(pkg: String, typeHint: String, importance: String, source: String = "deepseek") {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("package", pkg)
            put("type_hint", typeHint)
            put("importance", importance)
            put("source", source)
            put("created_at", System.currentTimeMillis())
        }

        val rowId = db.insertWithOnConflict(
            "notification_rules", null, values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
        if (rowId == -1L) {
            Log.w(TAG, "缓存没写进去: $pkg/$typeHint → $importance ($source)，insert 返回 -1")
        } else {
            Log.d(TAG, "缓存写入: $pkg/$typeHint → $importance ($source)")
        }
    }

    fun getRulesForPackage(pkg: String): List<Map<String, String>> {
        val db = readableDatabase
        val rules = mutableListOf<Map<String, String>>()
        db.rawQuery(
            "SELECT type_hint, importance, source, created_at FROM notification_rules WHERE package=? ORDER BY created_at DESC",
            arrayOf(pkg)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rules.add(mapOf(
                    "type_hint" to cursor.getString(cursor.getColumnIndexOrThrow("type_hint")),
                    "importance" to cursor.getString(cursor.getColumnIndexOrThrow("importance")),
                    "source" to cursor.getString(cursor.getColumnIndexOrThrow("source")),
                    "created_at" to cursor.getLong(cursor.getColumnIndexOrThrow("created_at")).toString()
                ))
            }
        }
        return rules
    }

    /** 删除指定规则。 */
    fun deleteRule(pkg: String, typeHint: String): Int =
        writableDatabase.delete(
            "notification_rules",
            "package=? AND type_hint=?",
            arrayOf(pkg, typeHint)
        )
}
