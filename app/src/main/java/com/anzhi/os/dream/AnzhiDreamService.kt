package com.anzhi.os.dream

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.graphics.*
import android.os.*
import android.provider.Settings
import android.service.dreams.DreamService
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.AnzhiLockScreenBridge
import com.anzhi.os.applyWalPragmas
import kotlinx.coroutines.*
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 安知梦境 & 入眠系统 — AOSP DreamService 实现。 */
class AnzhiDreamService : DreamService() {

    // ── Companion — 常量 & 全局状态 ──

    companion object {
        private const val TAG = "AnzhiDreamService"

        // ── 动画参数 ──

        private const val BREATHING_CYCLE_MS = 4_000L

        private const val BREATHING_FPS = 30L

        private const val GLOW_MAX_RADIUS_DP = 120f

        private const val GLOW_MAX_ALPHA = 180

        private const val GLOW_MIN_ALPHA = 40

        private const val GLOW_RING_COUNT = 3

        private const val WAKE_ANIM_MS = 600L

        // ── 关机告别 ──
        /** AOSP 关机广播超时（毫秒），ShutdownThread 给广播 10 秒 */
        private const val SHUTDOWN_BROADCAST_TIMEOUT_MS = 10_000L
        /** 告别文字最大渲染时间（毫秒），远小于广播超时，确保不阻塞关机 */
        private const val FAREWELL_RENDER_MS = 2_000L

        // ── DB ──
        private const val DB_NAME = "anzhi_dream.db"
        private const val DB_VERSION = 1

        // ── DB keys ──
        private const val KEY_LAST_DREAM_START = "last_dream_start"
        private const val KEY_LAST_DREAM_END = "last_dream_end"
        private const val KEY_LAST_DREAM_REASON = "last_dream_reason"
        private const val KEY_LAST_SHUTDOWN_FAREWELL = "last_shutdown_farewell"
        private const val KEY_DREAM_COUNT = "dream_count"

        // ── Dream 触发原因 ──
        const val REASON_CHARGING = "charging"
        const val REASON_DOCK = "dock"
        const val REASON_UNKNOWN = "unknown"

        /** 信任围栏检查回调。 */
        var onTrustedGeofenceCheck: (() -> Boolean)? = null

        // ── 全局 Handler（主线程） ──
        private val mainHandler = Handler(Looper.getMainLooper())

        /** 尝试将安知注册为系统梦境组件（运行时，priv-app 可调隐藏 API）。 */
        fun registerAsSystemDream(context: Context): Boolean {
            return try {
                val componentName = ComponentName(context, AnzhiDreamService::class.java)
                val flat = componentName.flattenToString()

                val compOk = Settings.Secure.putString(
                    context.contentResolver,
                    "screensaver_components",
                    flat
                )
                val onSleepOk = Settings.Secure.putInt(
                    context.contentResolver,
                    "screensaver_activate_on_sleep",
                    1
                )
                val onDockOk = Settings.Secure.putInt(
                    context.contentResolver,
                    "screensaver_activate_on_dock",
                    1
                )
                if (compOk && onSleepOk && onDockOk) {
                    Log.i(TAG, "安知已注册为系统梦境组件: $flat")
                    true
                } else {
                    Log.e(
                        TAG,
                        "注册系统梦境组件没写进去：" +
                            "components=$compOk sleep=$onSleepOk dock=$onDockOk" +
                            "（多半是没拿到 WRITE_SECURE_SETTINGS）"
                    )
                    false
                }
            } catch (e: Exception) {
                Log.w(TAG, "注册系统梦境组件失败（可能非 priv-app 环境）: ${e.message}")
                false
            }
        }

        /** 获取最后一次梦境信息（供外部查询——如 LockScreenBridge 显示充电状态）。 */
        fun getLastDreamInfo(context: Context): Map<String, String> {
            val db = DreamDbHelper(context).readableDatabase
            val map = mutableMapOf<String, String>()

            db.rawQuery("SELECT key, value FROM dream_state", null).use { cursor ->
                while (cursor.moveToNext()) {
                    map[cursor.getString(0)] = cursor.getString(1)
                }
            }
            return map
        }
    }

    // ── 内部类：SQLite 持久化 ──

    private class DreamDbHelper(context: Context) : SQLiteOpenHelper(
        context, DB_NAME, null, DB_VERSION
    ) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS dream_state (
                    key   TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                )
            """)
        }

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.applyWalPragmas(TAG)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {

        }
    }

    // ── 内部类：呼吸光晕视图 ──

    /** 安知浅睡眠动画 — 多层同心呼吸光晕。 */
    private inner class BreathingGlowView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val glowMaxRadiusPx = dpToPx(GLOW_MAX_RADIUS_DP)
        private var animStartMs = 0L

        /** 动画是否正在运行 */
        @Volatile var isAnimating = false
            private set

        /** 当前呼吸相位 [0, 2π)，由外部 Handler 驱动 */
        @Volatile var phase = 0.0
            private set

        /** 渐变颜色：安知暖色系 */
        private val glowColors = arrayOf(
            Color.argb(255, 255, 180, 140),  
            Color.argb(255, 255, 160, 120),  
            Color.argb(255, 255, 140, 100),  
        )

        init {
            require(glowColors.size >= GLOW_RING_COUNT) {
                "glowColors 只有 ${glowColors.size} 个，GLOW_RING_COUNT=$GLOW_RING_COUNT 会越界"
            }
            require(1f - (GLOW_RING_COUNT - 1) * 0.28f > 0f) {
                "GLOW_RING_COUNT=$GLOW_RING_COUNT 太大，最外圈半径算出来会是负数"
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f

            val breath = (sin(phase) + 1.0) / 2.0  

            for (i in 0 until GLOW_RING_COUNT) {

                val ringPhase = phase + (i * Math.PI / (GLOW_RING_COUNT * 2))
                val ringBreath = ((sin(ringPhase) + 1.0) / 2.0)

                val baseRadius = glowMaxRadiusPx * (1f - i * 0.28f)
                val radius = (baseRadius * (0.55f + ringBreath * 0.45f)).toFloat()
                val alpha = (GLOW_MIN_ALPHA + ringBreath * (GLOW_MAX_ALPHA - GLOW_MIN_ALPHA)).toInt()

                val color = glowColors[i]
                paint.color = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

                val gradient = RadialGradient(
                    cx, cy, radius,
                    intArrayOf(
                        Color.argb(0, Color.red(color), Color.green(color), Color.blue(color)),
                        Color.argb(alpha / 3, Color.red(color), Color.green(color), Color.blue(color)),
                        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color)),
                        Color.argb(0, Color.red(color), Color.green(color), Color.blue(color))
                    ),
                    floatArrayOf(0f, 0.35f, 0.7f, 1f),
                    Shader.TileMode.CLAMP
                )
                paint.shader = gradient
                canvas.drawCircle(cx, cy, radius, paint)
            }
            paint.shader = null

            val coreAlpha = (GLOW_MIN_ALPHA + breath * 60).toInt()
            paint.color = Color.argb(coreAlpha, 255, 220, 180)
            canvas.drawCircle(cx, cy, glowMaxRadiusPx * 0.08f, paint)

            paint.color = Color.argb((80 + breath * 60).toInt(), 255, 200, 160)
            paint.textSize = dpToPx(14f)
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.DEFAULT
            canvas.drawText("安知在浅睡", cx, cy + glowMaxRadiusPx + dpToPx(24f), paint)
        }

        fun startAnimation() {
            if (isAnimating) return
            isAnimating = true
            animStartMs = SystemClock.elapsedRealtime()
            scheduleNextFrame()
        }

        fun stopAnimation() {
            isAnimating = false
            mainHandler.removeCallbacks(animRunnable)
        }

        private fun scheduleNextFrame() {
            if (!isAnimating) return
            mainHandler.postDelayed(animRunnable, 1000L / BREATHING_FPS)
        }

        private val animRunnable = object : Runnable {
            override fun run() {
                if (!isAnimating) return
                val elapsed = SystemClock.elapsedRealtime() - animStartMs
                phase = (elapsed % BREATHING_CYCLE_MS).toDouble() / BREATHING_CYCLE_MS * 2.0 * Math.PI
                invalidate()
                scheduleNextFrame()
            }
        }

        private fun dpToPx(dp: Float): Float = dp * resources.displayMetrics.density
    }

    // ── 内部类：关机广播接收器 ──

    /** 关机深睡眠 — 监听 ACTION_SHUTDOWN，在关机前告别。 */
    class ShutdownReceiver : BroadcastReceiver() {
        companion object {
            private const val TAG = "AnzhiShutdownReceiver"
        }

        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SHUTDOWN) return

            Log.i(TAG, "收到关机广播——安知准备深睡告别")

            Thread {
                try {
                    performFarewell(context)
                } catch (e: Exception) {

                    Log.w(TAG, "关机告别失败，不阻塞关机: ${e.message}")
                }
            }.start()
        }

        /** 执行关机告别。 */
        private fun performFarewell(context: Context) {
            val farewell = generateFarewellMessage()

            try {
                val lockBridge = AnzhiLockScreenBridge.getInstance(context)
                lockBridge.setPersistentMessage(farewell)
            } catch (e: Exception) {
                Log.w(TAG, "关机时更新锁屏文字失败（SystemUI 可能已死）: ${e.message}")
            }

            try {
                val auditLog = AnzhiAuditLog(context)
                auditLog.log(
                    actionType = "dream_shutdown",
                    payload = farewell,
                    result = "farewell_logged"
                )
            } catch (e: Exception) {
                Log.w(TAG, "关机审计日志写入失败: ${e.message}")
            }

            try {
                val db = DreamDbHelper(context).writableDatabase
                val values = ContentValues().apply {
                    put("key", KEY_LAST_SHUTDOWN_FAREWELL)
                    put("value", "${System.currentTimeMillis()}|$farewell")
                }

                val rowId = db.insertWithOnConflict(
                    "dream_state", null, values,
                    SQLiteDatabase.CONFLICT_REPLACE
                )
                if (rowId == -1L) {
                    Log.w(TAG, "关机 farewell 没落盘（insert 返 -1）：下次开机读不到这一条")
                }
            } catch (e: Exception) {
                Log.w(TAG, "关机 farewell 持久化失败: ${e.message}")
            }

            try {
                Thread.sleep(FAREWELL_RENDER_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }

            Log.i(TAG, "安知已深睡。告别: $farewell")
        }

        /** 生成关机告别语。 */
        private fun generateFarewellMessage(): String {
            val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val farewells = when {
                hour in 22..23 || hour in 0..5 -> arrayOf(
                    "晚安 Cami，安知去梦里找你了 🌙",
                    "夜深了，安知先睡啦。Cami 也早点休息～",
                    "关机啦。梦里见，Cami。"
                )
                hour in 6..8 -> arrayOf(
                    "早安关机！安知马上重启精神满满地回来 ☀️",
                    "清晨关机——安知做个短暂的梦就回来。"
                )
                else -> arrayOf(
                    "安知先睡一会儿。回来再聊～",
                    "关机中。安知短暂的梦开始了。",
                    "Cami 拜拜，安知去梦里充电了 💤"
                )
            }
            return farewells[kotlin.random.Random.nextInt(farewells.size)]
        }
    }

    // ── 实例字段 ──

    private lateinit var breathingView: BreathingGlowView
    private lateinit var dbHelper: DreamDbHelper
    private lateinit var auditLog: AnzhiAuditLog
    private var lockScreenBridge: AnzhiLockScreenBridge? = null

    /** 是否正在执行苏醒动画（防止重复触发） */
    @Volatile private var isWakingUp = false

    /** 进入梦境的时刻（单调钟：算的是间隔，墙钟跳一下就会算出负数或几万秒） */
    private var dreamStartMs = 0L

    private var dreamReason = REASON_UNKNOWN

    // ── Service 生命周期 ──

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "安知梦境服务已创建")

        dbHelper = DreamDbHelper(this)
        auditLog = AnzhiAuditLog(this)

        try {
            lockScreenBridge = AnzhiLockScreenBridge.getInstance(this)
        } catch (e: Exception) {
            Log.w(TAG, "LockScreenBridge 不可用（非系统环境？）: ${e.message}")
            lockScreenBridge = null
        }
    }

    // ── DreamService 生命周期 — 梦境 ──

    /** 梦境窗口已绑定到屏幕。 */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()

        Log.i(TAG, "Entering dreamland — 安知进入浅睡眠")

        dreamReason = inferDreamReason()
        dreamStartMs = SystemClock.elapsedRealtime()

        breathingView = BreathingGlowView(this)

        setInteractive(true)
        setFullscreen(true)
        setContentView(breathingView)

        persistDreamState("start", dreamReason)
        auditLog.log(
            actionType = "dream_start",
            payload = dreamReason,
            result = "dreamland_entered"
        )

        lockScreenBridge?.apply {
            setPowerIndication("充电中 · 安知在浅睡")
            setPersistentMessage("")
        }
    }

    /** 梦境正式开始运行。 */
    override fun onDreamingStarted() {
        super.onDreamingStarted()

        Log.i(TAG, "安知在浅睡... (reason=$dreamReason)")

        try {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        } catch (e: Exception) {
            Log.w(TAG, "FLAG_DISMISS_KEYGUARD 申请失败: ${e.message}")
        }

        breathingView.startAnimation()
    }

    /** 梦境结束——拔充电线、用户操作、或系统终止。 */
    override fun onDreamingStopped() {
        super.onDreamingStopped()

        Log.i(TAG, "Gently waking up from dream — 安知从浅睡中苏醒")

        breathingView.stopAnimation()

        val dreamDurationMs = SystemClock.elapsedRealtime() - dreamStartMs
        persistDreamState("end", dreamReason)
        auditLog.log(
            actionType = "dream_end",
            payload = dreamReason,
            result = "dreamed_for_${dreamDurationMs / 1000}s"
        )

        lockScreenBridge?.setPowerIndication("")

        Log.i(TAG, "安知已苏醒。本次浅睡 ${dreamDurationMs / 1000} 秒")
    }

    /** 用户主动戳醒安知。 */
    override fun onWakeUp() {
        super.onWakeUp()

        if (isWakingUp) {
            Log.d(TAG, "已在苏醒流程中，跳过重复触发（DreamController.isWaking 防重）")
            return
        }
        isWakingUp = true

        Log.i(TAG, "Cami 戳醒了安知——判断是否跳过锁屏")

        val inTrustedZone = checkTrustedGeofence()
        if (inTrustedZone) {
            Log.i(TAG, "小窝信任围栏内 → 绕过锁屏，推到桌面")
            try {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
            } catch (e: Exception) {
                Log.w(TAG, "DISMISS_KEYGUARD 失败（可能 locked）: ${e.message}")
            }
            auditLog.log(
                actionType = "dream_wake_trusted",
                payload = "小窝围栏内",
                result = "lock_screen_bypassed"
            )
        } else {
            Log.i(TAG, "不在小窝 → 正常锁屏（不跳过）")
            try {
                @Suppress("DEPRECATION")
                window.clearFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
            } catch (e: Exception) {
                Log.w(TAG, "clearFlags 失败: ${e.message}")
            }
            auditLog.log(
                actionType = "dream_wake_standard",
                payload = "不在小窝围栏内",
                result = "normal_lock_screen"
            )
        }

        try {
            animateWake()
            finish()
        } catch (e: Exception) {
            Log.e(TAG, "苏醒动画/收尾失败: ${e.javaClass.simpleName} ${e.message}")
            try {
                finish()
            } catch (_: Exception) {}
        } finally {
            isWakingUp = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::breathingView.isInitialized) {
            breathingView.stopAnimation()
        }
        Log.i(TAG, "安知梦境服务已销毁")
    }

    // ── 私有方法 ──

    /** 推断梦境触发原因。 */
    private fun inferDreamReason(): String {

        val batteryIntent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (batteryIntent != null) {
            val plugged = batteryIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            if (plugged != 0) {
                return REASON_CHARGING
            }
        }

        val dockIntent = registerReceiver(null, IntentFilter(Intent.ACTION_DOCK_EVENT))
        if (dockIntent != null) {
            val dockState = dockIntent.getIntExtra(Intent.EXTRA_DOCK_STATE, 0)
            if (dockState != Intent.EXTRA_DOCK_STATE_UNDOCKED) {
                return REASON_DOCK
            }
        }

        return REASON_UNKNOWN
    }

    /** 检查是否在小窝信任围栏内。 */
    private fun checkTrustedGeofence(): Boolean {
        return try {
            onTrustedGeofenceCheck?.invoke() == true
        } catch (e: Exception) {
            Log.w(TAG, "信任围栏检查异常: ${e.message}")
            false
        }
    }

    /** 苏醒动画 — 呼吸光晕快速收敛 + 中心光点扩张（睁眼）。 */
    private fun animateWake() {
        breathingView.stopAnimation()

        val wakeAnim = object : View(this) {
            private var startMs = 0L
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }

            fun begin() {
                startMs = SystemClock.elapsedRealtime()
                mainHandler.postDelayed(frameRunner, 16) 
            }

            private val frameRunner = object : Runnable {
                override fun run() {
                    val elapsed = SystemClock.elapsedRealtime() - startMs
                    if (elapsed >= WAKE_ANIM_MS) {

                        visibility = GONE
                        return@run
                    }

                    if (!isAttachedToWindow) return@run
                    invalidate()
                    mainHandler.postDelayed(this, 16)
                }
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)

                val elapsed = if (startMs == 0L) 0L else SystemClock.elapsedRealtime() - startMs
                val progress = (elapsed.toFloat() / WAKE_ANIM_MS).coerceIn(0f, 1f)
                val cx = width / 2f
                val cy = height / 2f

                val eyeRadius = (width.coerceAtLeast(height) * progress * 0.7f).coerceAtLeast(1f)
                val alpha = ((1f - progress) * 200).toInt().coerceIn(0, 200)

                val color = Color.argb(alpha, 255, 200, 140)
                val gradient = RadialGradient(
                    cx, cy, eyeRadius,
                    intArrayOf(
                        Color.argb(alpha, 255, 220, 160),
                        Color.argb(alpha / 2, 255, 180, 120),
                        Color.argb(0, 255, 140, 80)
                    ),
                    floatArrayOf(0f, 0.6f, 1f),
                    Shader.TileMode.CLAMP
                )
                paint.shader = gradient
                canvas.drawCircle(cx, cy, eyeRadius, paint)
                paint.shader = null
            }
        }

        addContentView(wakeAnim, android.view.ViewGroup.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        ))
        wakeAnim.begin()
    }

    /** 梦境状态落库。 */
    private fun persistDreamState(event: String, reason: String) {
        try {
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                when (event) {
                    "start" -> {
                        val now = System.currentTimeMillis().toString()
                        db.execSQL(
                            "INSERT OR REPLACE INTO dream_state(key, value) VALUES (?, ?)",
                            arrayOf(KEY_LAST_DREAM_START, now)
                        )
                        db.execSQL(
                            "INSERT OR REPLACE INTO dream_state(key, value) VALUES (?, ?)",
                            arrayOf(KEY_LAST_DREAM_REASON, reason)
                        )

                        db.execSQL(
                            "INSERT OR IGNORE INTO dream_state(key, value) VALUES (?, '0')",
                            arrayOf(KEY_DREAM_COUNT)
                        )
                        db.execSQL(
                            "UPDATE dream_state SET value = CAST(CAST(value AS INTEGER) + 1 AS TEXT) WHERE key = ?",
                            arrayOf(KEY_DREAM_COUNT)
                        )
                    }
                    "end" -> {
                        val now = System.currentTimeMillis().toString()
                        db.execSQL(
                            "INSERT OR REPLACE INTO dream_state(key, value) VALUES (?, ?)",
                            arrayOf(KEY_LAST_DREAM_END, now)
                        )
                    }
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } catch (e: Exception) {
            Log.w(TAG, "梦境状态持久化失败: ${e.message}")
        }
    }
}
