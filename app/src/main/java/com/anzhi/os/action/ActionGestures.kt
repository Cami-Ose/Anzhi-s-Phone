package com.anzhi.os.action

/* ---- 手势与坐标：滑动/点击/坐标换算（自 ActionExecutor） ---- */

import kotlin.math.abs

/** 归一化坐标的边界留白。太贴屏幕边缘的手势会被系统判成返回或呼出。 */
const val SWIPE_EDGE_MIN_X = 20
const val SWIPE_EDGE_MIN_TOP = 10
const val SWIPE_EDGE_MIN_BOTTOM = 10

/** 位移小于这个值会被判成点击，不是滑动。 */
const val SWIPE_MIN_SPAN = 30

/** 夹紧后的滑动终点。 */
data class SafeSwipe(
    val x1: Int, val y1: Int, val x2: Int, val y2: Int,
    val notes: List<String>,
)

/** 把模型给的归一化滑动路径夹进安全区（纯函数，不碰 Android 类型）。 */
fun clampSwipeToSafeArea(x1: Int, y1: Int, x2: Int, y2: Int): SafeSwipe? {
    fun clampX(v: Int) = v.coerceIn(SWIPE_EDGE_MIN_X, 1000 - SWIPE_EDGE_MIN_X)
    fun clampY(v: Int) = v.coerceIn(SWIPE_EDGE_MIN_TOP, 1000 - SWIPE_EDGE_MIN_BOTTOM)

    var ax1 = clampX(x1)
    var ay1 = clampY(y1)
    var ax2 = clampX(x2)
    var ay2 = clampY(y2)

    val vertical = abs(ay2 - ay1) >= abs(ax2 - ax1)
    val delta = if (vertical) ay2 - ay1 else ax2 - ax1
    if (delta == 0) return null

    if (abs(delta) < SWIPE_MIN_SPAN) {
        val sign = if (delta > 0) 1 else -1

        if (vertical) {
            ay2 = (ay1 + sign * SWIPE_MIN_SPAN).coerceIn(
                SWIPE_EDGE_MIN_TOP, 1000 - SWIPE_EDGE_MIN_BOTTOM,
            )
            if (abs(ay2 - ay1) < SWIPE_MIN_SPAN) {
                ay1 = (ay2 - sign * SWIPE_MIN_SPAN).coerceIn(
                    SWIPE_EDGE_MIN_TOP, 1000 - SWIPE_EDGE_MIN_BOTTOM,
                )
            }

            if (abs(ay2 - ay1) < SWIPE_MIN_SPAN) return null
        } else {
            ax2 = (ax1 + sign * SWIPE_MIN_SPAN).coerceIn(
                SWIPE_EDGE_MIN_X, 1000 - SWIPE_EDGE_MIN_X,
            )
            if (abs(ax2 - ax1) < SWIPE_MIN_SPAN) {
                ax1 = (ax2 - sign * SWIPE_MIN_SPAN).coerceIn(
                    SWIPE_EDGE_MIN_X, 1000 - SWIPE_EDGE_MIN_X,
                )
            }
            if (abs(ax2 - ax1) < SWIPE_MIN_SPAN) return null
        }
    }

    val notes = ArrayList<String>(4)
    if (ax1 != x1 || ay1 != y1) notes.add("起点 norm=($x1,$y1)→($ax1,$ay1)")
    if (ax2 != x2 || ay2 != y2) notes.add("终点 norm=($x2,$y2)→($ax2,$ay2)")

    return SafeSwipe(ax1, ay1, ax2, ay2, notes)
}
