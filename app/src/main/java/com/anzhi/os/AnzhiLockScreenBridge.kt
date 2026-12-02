package com.anzhi.os

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kotlinx.coroutines.*

/** 安知锁屏文字桥接 — KeyguardIndicationController 数据层。 */
class AnzhiLockScreenBridge private constructor(
    private val context: Context
) {
    companion object {
        private const val TAG = "AnzhiLockScreenBridge"
        private const val DB_NAME = "anzhi_lockscreen.db"
        private const val DB_VERSION = 1

        const val TRANSIENT_DURATION_MS = 3_500L

        private const val KEY_PERSISTENT_MESSAGE = "persistent_message"
        private const val KEY_TRANSIENT_MESSAGE = "transient_message"
        private const val KEY_TRANSIENT_EXPIRES_AT = "transient_expires_at"
        private const val KEY_POWER_INDICATION = "power_indication"
        private const val KEY_POWER_INDICATION_ENABLED = "power_indication_enabled"
        private const val KEY_LAST_UPDATED = "last_updated"

        /** SystemUI 画锁屏那行字读的键（AnzhiKeyguardTuning 的 IND_TEXT）。 */
        private const val KEY_LS_IND_TEXT = "anzhi_ls_ind_text"

        @Volatile
        private var instance: AnzhiLockScreenBridge? = null

        /** 获取单例。 */
        fun getInstance(context: Context): AnzhiLockScreenBridge {
            return instance ?: synchronized(this) {
                instance ?: AnzhiLockScreenBridge(
                    context.applicationContext
                ).also { instance = it }
            }
        }
    }

    // ── 内部组件 ──

    private val dbHelper = LockScreenDbHelper(context)
    private val mainScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** 投递回调到主线程。 */
    private fun postToMain(what: String, block: () -> Unit) {
        mainScope.launch {
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "$what 回调失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    // ── 内存缓存（避免频繁读 DB） ──

    private val lock = Any()
    private var persistentMessage: String? = null
    private var persistentMessageDirty = true

    private var transientMessage: String? = null
    private var transientExpiresAt: Long = 0L

    /** 瞬态之前那行持久文字 —— 过期后要换回去。 */
    private var transientPrevText: String? = null

    /** 连发瞬态时，后一条要把前一条的恢复任务取消。 */
    private var transientRestoreJob: java.util.TimerTask? = null
    private var transientTimer: java.util.Timer? = null

    private var powerIndication: String? = null
    private var powerIndicationEnabled: Boolean = true

    // ── 回调 ──

    /** 锁屏文字变化回调。 */
    var onPersistentMessageChanged: ((message: String?) -> Unit)? = null
    var onTransientIndicationRequested: ((message: String) -> Unit)? = null
    var onPowerIndicationChanged: ((text: String?) -> Unit)? = null

    init {

        restoreFromDb()
    }

    // ── 公开 API：持久锁屏文字 ──

    /** 设置持久锁屏文字。 */
    fun setPersistentMessage(message: String?) {
        val text = if (message.isNullOrBlank()) null else message.trim()
        synchronized(lock) {
            persistentMessage = text

            val stored = persist(KEY_PERSISTENT_MESSAGE, text ?: "")
            persistentMessageDirty = !stored
            persist(KEY_LAST_UPDATED, System.currentTimeMillis().toString())
        }

        // 锁屏那行字由 SystemUI 画：它读 Settings.Secure 的 anzhi_ls_ind_text
        // （AnzhiKeyguardTuning，有 ContentObserver 实时生效）。不写这一下，
        // 上面存进本地库的那份只有 app 自己看得见。
        writeKeyguardText(text)

        Log.i(TAG, "持久锁屏文字: ${message?.take(80) ?: "(已清除)"}")

        postToMain("持久锁屏文字") {
            onPersistentMessageChanged?.invoke(
                if (message.isNullOrBlank()) null else message.trim()
            )
        }
    }

    /** 把锁屏文字递到 SystemUI 读的那个键上；写不进去只记日志，不抛。 */
    private fun writeKeyguardText(text: String?) {
        try {
            val cr = context.contentResolver
            if (text == null) {
                // 删键而不是写空串：删掉之后 SystemUI 用回它自己的默认文案，
                // 写空串会连那行默认的「欢迎回家」一起抹了。
                android.provider.Settings.Secure.putString(cr, KEY_LS_IND_TEXT, null)
            } else {
                android.provider.Settings.Secure.putString(cr, KEY_LS_IND_TEXT, text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "锁屏文字没递到 SystemUI: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 清除持久锁屏文字。 */
    fun clearPersistentMessage() {
        setPersistentMessage(null)
    }

    // ── 公开 API：瞬态锁屏提示 ──

    /**
     * 显示瞬态锁屏提示（3.5 秒短暂提醒）。
     *
     * 怎么让它真出现在锁屏上：SystemUI 那套（`AnzhiKeyguardTuning`）只认 `anzhi_ls_ind_text`，
     * 没有单独的「瞬态」键。所以这里**借持久文字那条通道**：先把原来的字记下来，
     * 写进这一句，3.5 秒后再把原来的换回去。
     *
     * 为什么不去 SystemUI 加一个新键：那要整包镜像才生效，`--anzhi-only` 覆盖不到。
     * 借现成通道只需要改 app，编完装 APK 就能验证。
     *
     * 两个坑：
     * - 恢复时如果这中间她已经换了新的持久文字，**不能拿旧值盖回去**，要先比一下。
     * - 连发两条瞬态：后一条要把前一条的恢复任务取消，否则先响的那条会把后一条提前抹掉。
     */
    fun showTransient(message: String) {
        if (message.isBlank()) return
        val trimmed = message.trim()

        synchronized(lock) {
            // 记住「瞬态之前那行是什么」，只记第一次（连发时不能记成上一条瞬态）
            if (transientRestoreJob == null) {
                transientPrevText = persistentMessage
            }
            transientMessage = trimmed
            transientExpiresAt = System.currentTimeMillis() + TRANSIENT_DURATION_MS
            persist(KEY_TRANSIENT_MESSAGE, trimmed)
            persist(KEY_TRANSIENT_EXPIRES_AT, transientExpiresAt.toString())

            transientRestoreJob?.cancel()
            transientRestoreJob = scheduleRestore(transientPrevText)
        }

        writeKeyguardText(trimmed)
        Log.d(TAG, "瞬态锁屏提示: ${message.take(80)}")

        postToMain("瞬态锁屏提示") {
            onTransientIndicationRequested?.invoke(trimmed)
        }
    }

    /**
     * 3.5 秒后把锁屏那行换回原样。
     *
     * `expectedPrev` 是排这条任务那一刻的「原来那行」。恢复前再比一次，
     * 因为这几秒里她可能已经设了新的持久文字 —— 那就不该被这条瞬态顶掉。
     */
    private fun scheduleRestore(expectedPrev: String?): java.util.TimerTask {
        val timer = transientTimer ?: java.util.Timer("anzhi-ls-transient", true).also {
            transientTimer = it
        }
        val task = object : java.util.TimerTask() {
            override fun run() {
                var current: String? = null
                var stale = false
                synchronized(lock) {
                    if (transientRestoreJob !== this) {
                        stale = true
                    } else {
                        transientRestoreJob = null
                        transientMessage = null
                        transientExpiresAt = 0L
                        persist(KEY_TRANSIENT_MESSAGE, "")
                        persist(KEY_TRANSIENT_EXPIRES_AT, "0")
                        current = persistentMessage
                    }
                }
                if (stale) return

                // 这期间她换过持久文字 ⇒ 让新的那份留在屏幕上，不覆盖
                if (current != expectedPrev) {
                    Log.d(TAG, "瞬态提示过期，但持久文字已被改过 ⇒ 恢复成当前那行")
                    writeKeyguardText(current)
                } else {
                    writeKeyguardText(expectedPrev)
                }
            }
        }
        runCatching { timer.schedule(task, TRANSIENT_DURATION_MS) }
            .onFailure { e ->
                Log.w(TAG, "瞬态恢复任务没排上: ${e.javaClass.simpleName} ${e.message}")
            }
        return task
    }

    // ── 公开 API：充电指示覆写 ──

    /** 覆写锁屏底部的充电/电源指示文字。 */
    fun setPowerIndication(text: String?) {
        synchronized(lock) {
            powerIndication = text?.takeIf { it.isNotBlank() }
            persist(KEY_POWER_INDICATION, powerIndication ?: "")
            persist(KEY_LAST_UPDATED, System.currentTimeMillis().toString())
        }

        Log.d(TAG, "充电指示: ${text?.take(80) ?: "(默认)"}")

        postToMain("充电指示") {
            onPowerIndicationChanged?.invoke(
                if (text.isNullOrBlank()) null else text.trim()
            )
        }
    }

    /** 启用/禁用安知的充电指示覆写。 */
    fun setPowerIndicationEnabled(enabled: Boolean) {
        synchronized(lock) {
            powerIndicationEnabled = enabled
            persist(KEY_POWER_INDICATION_ENABLED, enabled.toString())
        }

        if (!enabled) {

            postToMain("充电指示恢复默认") {
                onPowerIndicationChanged?.invoke(null)
            }
        } else {

            val text = synchronized(lock) { powerIndication }
            if (text != null) {
                postToMain("充电指示重新应用") {
                    onPowerIndicationChanged?.invoke(text)
                }
            }
        }
    }

    // ── 内部：持久化 ──

    private fun restoreFromDb() {
        val restored = synchronized(lock) {
            persistentMessage = get(KEY_PERSISTENT_MESSAGE, "")
                .takeIf { it.isNotBlank() }
            persistentMessageDirty = false

            transientMessage = get(KEY_TRANSIENT_MESSAGE, "")
                .takeIf { it.isNotBlank() }
            transientExpiresAt = get(KEY_TRANSIENT_EXPIRES_AT, "0")
                .toLongOrNull() ?: 0L

            if (transientMessage != null &&
                System.currentTimeMillis() > transientExpiresAt) {
                transientMessage = null
                transientExpiresAt = 0L
            }

            powerIndication = get(KEY_POWER_INDICATION, "")
                .takeIf { it.isNotBlank() }
            powerIndicationEnabled = get(KEY_POWER_INDICATION_ENABLED, "true")
                .toBoolean()

            persistentMessage
        }
        Log.d(TAG, "锁屏状态已从 DB 恢复: persistent=${restored?.take(40)}")
    }

    /** 重启后这条提醒就没了，而日志里只有一行 warn。 */
    /** 落盘一个 key。 */
    private fun persist(key: String, value: String): Boolean {
        return try {
            val db = dbHelper.writableDatabase
            val values = ContentValues().apply {
                put("key", key)
                put("value", value)
            }
            val rowId = db.insertWithOnConflict(
                "lockscreen_state", null, values,
                SQLiteDatabase.CONFLICT_REPLACE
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
    }

    private fun get(key: String, default: String): String {
        return try {
            val db = dbHelper.readableDatabase
            val cursor = db.rawQuery(
                "SELECT value FROM lockscreen_state WHERE key = ?",
                arrayOf(key)
            )
            cursor.use { c ->
                if (c.moveToFirst()) c.getString(0) else default
            }
        } catch (e: Exception) {
            Log.w(TAG, "读取失败: $key — ${e.message}")
            default
        }
    }

    // ── SQLite Helper ──

    private class LockScreenDbHelper(context: Context) : SQLiteOpenHelper(
        context, DB_NAME, null, DB_VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE lockscreen_state (
                    key   TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
            """)
        }

        override fun onUpgrade(
            db: SQLiteDatabase,
            oldVersion: Int,
            newVersion: Int
        ) {

        }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.applyWalPragmas(TAG)
        }
    }
}
