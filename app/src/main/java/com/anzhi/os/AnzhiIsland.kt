package com.anzhi.os

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator

/** 岛上一条事件。 */

const val ISLAND_PRIORITY_LOW = 10
const val ISLAND_PRIORITY_NORMAL = 20
const val ISLAND_PRIORITY_HIGH = 30
const val ISLAND_PRIORITY_URGENT = 40

data class IslandState(
    val id: String,
    val title: String,
    val detail: String = "",
    val accent: Int = 0xFF8B5CF6.toInt(),
    val priority: Int = ISLAND_PRIORITY_NORMAL,
    val progress: Float? = null,
    val sticky: Boolean = false
)

/**
 * 顶部胶囊：有事件展开，没事件缩回去。
 *
 * 挂在 `com.anzhi.os` 进程里，用 `TYPE_APPLICATION_OVERLAY`（与全局水印同一条通道）。
 * 不走 SystemUI 插件：那条路要多编一个模块 + 白名单 + 刷 system_ext，
 * 而这里要的只是"能画在自己窗口上"。
 */
object AnzhiIsland {

    private const val TAG = "AnzhiIsland"

    private const val COMPACT_W_DP = 104
    private const val COMPACT_H_DP = 36
    private const val EXPANDED_W_DP = 300
    private const val EXPANDED_H_DP = 76

    private var ctl: Controller? = null

    fun attach(context: Context) {
        if (ctl != null) return
        ctl = Controller(context.applicationContext)
        Log.i(TAG, "岛已挂上")
    }

    fun detach() {
        ctl?.release()
        ctl = null
    }

    fun show(state: IslandState, autoCollapseMs: Long = 4_000L) {
        ctl?.show(state, autoCollapseMs)
    }

    fun hide(id: String? = null) {
        ctl?.hide(id)
    }

    /** 当前岛上是不是正挂着这个 id。 */
    fun isShowing(id: String): Boolean = ctl?.current?.id == id

    private class Controller(private val context: Context) {

        private val wm =
            context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        private val handler = Handler(Looper.getMainLooper())
        private val density = context.resources.displayMetrics.density

        /** 状态栏高度（dp）。读不到就按 32dp 这个最常见值。 */
        private val statusBarH: Int = run {
            val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val px = if (id > 0) context.resources.getDimensionPixelSize(id) else 0
            if (px > 0) (px / density).toInt() else 32
        }

        private var view: AnzhiIslandView? = null
        private var params: WindowManager.LayoutParams? = null
        private var anim: ValueAnimator? = null
        private var collapseTask: Runnable? = null
        private var pulse: ValueAnimator? = null

        var current: IslandState? = null
            private set

        private var expand = 0f

        private fun dp(v: Int): Int = (v * density).toInt()

        fun show(state: IslandState, autoCollapseMs: Long) {
            val cur = current
            if (cur != null && cur.sticky && state.priority < cur.priority) {
                Log.i(TAG, "让位：${state.id}(${state.priority}) < ${cur.id}(${cur.priority})")
                return
            }
            current = state
            ensureView()
            view?.state = state
            animateTo(1f)
            armCollapse(autoCollapseMs)
        }

        fun hide(id: String?) {
            val cur = current ?: return
            if (id != null && cur.id != id) return
            cancelCollapse()
            current = null
            animateTo(0f) { removeView() }
        }

        fun release() {
            cancelCollapse()
            anim?.cancel()
            anim = null
            pulse?.cancel()
            pulse = null
            removeView()
            current = null
        }

        private fun ensureView() {
            if (view != null) return
            val v = AnzhiIslandView(context)
            val w = dp(COMPACT_W_DP)
            val h = dp(COMPACT_H_DP)
            val p = WindowManager.LayoutParams(
                w,
                h,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                // 层级 11 < 状态栏 15：贴着顶边会被状态栏整条盖住。
                // 让到状态栏下沿之外，省掉争层这一整类风险。
                y = dp(statusBarH + 6)
            }
            v.onTap = { hide(null) }
            try {
                wm.addView(v, p)
                view = v
                params = p
                startPulse()
                Log.i(TAG, "岛窗口已加上（${w}x${h}）")
            } catch (e: Exception) {
                Log.w(TAG, "岛窗口挂不上: ${e.javaClass.simpleName} ${e.message}")
                view = null
                params = null
            }
        }

        private fun removeView() {
            val v = view ?: return
            try {
                wm.removeView(v)
            } catch (e: Exception) {
                Log.w(TAG, "岛窗口移除失败: ${e.message}")
            }
            view = null
            params = null
            pulse?.cancel()
            pulse = null
            expand = 0f
        }

        private fun animateTo(target: Float, onEnd: (() -> Unit)? = null) {
            anim?.cancel()
            val from = expand
            val a = ValueAnimator.ofFloat(from, target).apply {
                duration = if (target > from) 260L else 200L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    expand = va.animatedValue as Float
                    applyFrame()
                }
            }
            a.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a2: android.animation.Animator) {
                    if (anim === a) anim = null
                    onEnd?.invoke()
                }
            })
            anim = a
            a.start()
        }

        /** 把当前 expand 摊到"窗口尺寸 + 画法"上。 */
        private fun applyFrame() {
            val v = view ?: return
            val p = params ?: return
            val w = lerp(dp(COMPACT_W_DP), dp(EXPANDED_W_DP), expand)
            val h = lerp(dp(COMPACT_H_DP), dp(EXPANDED_H_DP), expand)
            v.expand = expand
            if (p.width != w || p.height != h) {
                p.width = w
                p.height = h
                try {
                    wm.updateViewLayout(v, p)
                } catch (e: Exception) {
                    Log.w(TAG, "岛窗口改尺寸失败: ${e.message}")
                }
            }
            v.invalidate()
        }

        private fun lerp(a: Int, b: Int, t: Float): Int = (a + (b - a) * t).toInt()

        private fun startPulse() {
            if (pulse != null) return
            val v = view ?: return
            pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_100L
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                addUpdateListener { va ->
                    view?.pulse = va.animatedValue as Float
                    view?.invalidate()
                    v.invalidate()
                }
                start()
            }
        }

        private fun armCollapse(ms: Long) {
            cancelCollapse()
            if (current?.sticky == true) return
            val r = Runnable { hide(null) }
            collapseTask = r
            handler.postDelayed(r, ms)
        }

        private fun cancelCollapse() {
            collapseTask?.let { handler.removeCallbacks(it) }
            collapseTask = null
        }
    }

    /** 只画不排版：胶囊、圆点、两行字、可选进度条。 */
    private class AnzhiIslandView(ctx: Context) : View(ctx) {

        var state: IslandState? = null
        var expand: Float = 0f
        var pulse: Float = 0f
        var onTap: (() -> Unit)? = null

        private val density = resources.displayMetrics.density

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF00B0B10.toInt()
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x33FFFFFF
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = 13f * density
            typeface = Typeface.DEFAULT_BOLD
        }
        private val detailPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xB3FFFFFF.toInt()
            textSize = 11f * density
            typeface = Typeface.DEFAULT
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val rect = RectF()

        init {
            setWillNotDraw(false)
            isClickable = true
        }

        override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
            if (event.actionMasked == android.view.MotionEvent.ACTION_UP) {
                onTap?.invoke()
                return true
            }
            return true
        }

        private fun dp(v: Float): Float = v * density

        override fun onDraw(canvas: Canvas) {
            val s = state ?: return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return

            val t = expand.coerceIn(0f, 1f)
            val radius = if (t < 0.5f) h / 2f else h / 2f - (h / 2f - dp(18f)) * ((t - 0.5f) / 0.5f)

            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, radius, radius, bgPaint)
            canvas.drawRoundRect(
                dp(0.5f), dp(0.5f), w - dp(0.5f), h - dp(0.5f),
                radius, radius, strokePaint
            )

            val dotCx = dp(18f)
            val dotCy = h / 2f
            val dotR = dp(3.5f)

            glowPaint.color = (s.accent and 0x00FFFFFF) or (((0x30 + 0x50 * pulse).toInt() and 0xFF) shl 24)
            canvas.drawCircle(dotCx, dotCy, dotR * 2.4f, glowPaint)

            dotPaint.color = s.accent
            canvas.drawCircle(dotCx, dotCy, dotR, dotPaint)

            val textLeft = dotCx + dp(12f)
            val textRight = w - dp(14f)

            if (t < 0.5f) {
                val one = TextUtils.ellipsize(
                    s.title, titlePaint, textRight - textLeft, TextUtils.TruncateAt.END
                )
                val fm = titlePaint.fontMetrics
                val baseline = h / 2f - (fm.ascent + fm.descent) / 2f
                canvas.drawText(one, 0, one.length, textLeft, baseline, titlePaint)
            } else {
                val one = TextUtils.ellipsize(
                    s.title, titlePaint, textRight - textLeft, TextUtils.TruncateAt.END
                )
                val two = if (s.detail.isNotEmpty()) {
                    TextUtils.ellipsize(
                        s.detail, detailPaint, textRight - textLeft, TextUtils.TruncateAt.END
                    )
                } else ""

                val hasBar = s.progress != null
                val blockBottom = if (hasBar) h - dp(14f) else h
                val blockTop = dp(10f)
                val gap = dp(3f)
                val fm1 = titlePaint.fontMetrics
                val fm2 = detailPaint.fontMetrics
                val h1 = fm1.descent - fm1.ascent
                val h2 = fm2.descent - fm2.ascent
                val total = h1 + if (two.isEmpty()) 0f else gap + h2
                var y = blockTop + ((blockBottom - blockTop) - total) / 2f

                canvas.drawText(one, 0, one.length, textLeft, y - fm1.ascent, titlePaint)
                y += h1 + gap
                if (two.isNotEmpty()) {
                    canvas.drawText(two, 0, two.length, textLeft, y - fm2.ascent, detailPaint)
                }
            }

            s.progress?.let { p ->
                val barTop = h - dp(9f)
                val barH = dp(3f)
                val left = textLeft
                val right = w - dp(14f)
                barPaint.color = 0x33FFFFFF
                canvas.drawRoundRect(
                    left, barTop, right, barTop + barH, barH / 2f, barH / 2f, barPaint
                )
                barPaint.color = s.accent
                val filled = left + (right - left) * p.coerceIn(0f, 1f)
                canvas.drawRoundRect(
                    left, barTop, filled, barTop + barH, barH / 2f, barH / 2f, barPaint
                )
            }
        }
    }
}
