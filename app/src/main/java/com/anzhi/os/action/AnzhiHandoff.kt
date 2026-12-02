package com.anzhi.os.action

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/**
 * 「我把手放下了，你来」（PLAN 九½ · `handoff_user`）。
 *
 * 参考实现里这条路是**一个状态**，不是一个界面：
 * agent 碰到做不下去的地方（登录页、验证码、要她自己看的界面）
 * 就说一句「这一步得你来做」，然后把控制权交出去，等人做完再来一下。
 *
 * 我们这边**不造界面** —— 跟 `ask_user` 同一个道理：
 * 手机侧已经有「开口」的通路（通知栏 + 锁屏 + 聊天），
 * 交还本身是**把手拿开**：回到桌面、不再注入触摸，
 * 让她自己的手指能落在她想点的地方。
 *
 * 三条不许：
 * ① **不许一边说交还一边继续注入触摸** —— 那她点了半天全被抢走，比不交还更坏。
 * ② **不许把「交给谁」含糊掉** —— 交还就是交给这台手机前面的人，没有第三方。
 * ③ **不许假装她做完了** —— 她没说她做完了，就是还没做完。
 */
object AnzhiHandoff {

    private const val TAG = "AnzhiHandoff"

    /** 原因太长没意义，通知栏也放不下。 */
    const val MAX_REASON_CHARS = 200

    /** 一次交还最多挂这么久，到点自动收回 —— 免得忘了收、一整天都不管。 */
    const val DEFAULT_GRACE_MS = 10 * 60_000L

    /** 让步时长上限。 */
    const val MAX_GRACE_MS = 60 * 60_000L

    /** 当前这一手交出去了没有。 */
    private data class Handoff(
        val reason: String,
        val atMs: Long,
        val graceMs: Long,
    ) {
        fun expired(nowMs: Long): Boolean = nowMs - atMs >= graceMs
    }

    private val current = AtomicReference<Handoff?>(null)

    /** 现在有没有交还中（别的动作要据此让路）。 */
    fun isHandedOff(): Boolean = current.get() != null

    /** 交还中且没过期。 */
    fun isActive(nowMs: Long = System.currentTimeMillis()): Boolean {
        val h = current.get() ?: return false
        if (h.expired(nowMs)) {
            // 过期了自己收回来，别留一个永远「交还中」的状态
            current.compareAndSet(h, null)
            Log.i(TAG, "交还超时，自动收回（${h.reason.take(40)}）")
            return false
        }
        return true
    }

    /**
     * 把控制权交出去。
     *
     * @return 真交出去了才 true。**原因空着就不交** ——
     *         「我交还了但不说为什么」等于什么都没说，她只看到手机突然不听话了。
     */
    fun handOff(
        context: Context,
        reason: String,
        graceMs: Long = DEFAULT_GRACE_MS,
        goHome: Boolean = true,
    ): Boolean {
        val r = reason.trim()
        if (r.isEmpty()) {
            Log.w(TAG, "原因为空，不交还 —— 她只会觉得手机突然不听话了")
            return false
        }
        val grace = graceMs.coerceIn(1_000L, MAX_GRACE_MS)
        val h = Handoff(r.take(MAX_REASON_CHARS), System.currentTimeMillis(), grace)

        // ⚠️ 先记状态、再动手 —— 顺序反了的话，
        // goHome() 期间冒出来的动作还是会被执行
        current.set(h)
        Log.i(TAG, "交还控制权：${r.take(60)}（${grace / 1000}s 后自动收回）")

        if (goHome) {
            // 回到桌面 = 把手拿开。她自己的手指能落在她想点的地方。
            // 不销毁任务、不强杀 App —— 那是抢，不是让。
            val went = goHome(context)
            if (!went) {
                // 连桌面都回不去，这一手就没真的交出去
                current.compareAndSet(h, null)
                Log.w(TAG, "回不到桌面，撤销交还（不能一边说交还一边留在她面前）")
                return false
            }
        }
        return true
    }

    /** 她做完了（或者她自己说了算），收回控制权。@return true = 本来就在交还中。 */
    fun resume(reason: String = "她自己接着来"): Boolean {
        val h = current.getAndSet(null) ?: return false
        val lasted = (System.currentTimeMillis() - h.atMs) / 1000
        Log.i(TAG, "收回控制权（交还了 ${lasted}s，$reason）")
        return true
    }

    /** 给上下文用：她要不要知道「我刚才把手机交给她了」。 */
    fun snapshot(nowMs: Long = System.currentTimeMillis()): JSONObject? {
        val h = current.get() ?: return null
        if (h.expired(nowMs)) {
            current.compareAndSet(h, null)
            return null
        }
        return JSONObject().apply {
            put("reason", h.reason)
            put("seconds_ago", ((nowMs - h.atMs) / 1000).toInt())
        }
    }

    /** 回桌面。用 KEYCODE_HOME，不 kill 任何东西。 */
    private fun goHome(context: Context): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as? android.app.ActivityManager
        // 优先走 input 注入 HOME（系统签名下可用），失败再退回 am
        val ok = try {
            val im = context.getSystemService(Context.INPUT_SERVICE)
                as? android.hardware.input.InputManager
            if (im != null) {
                val down = android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_DOWN,
                    android.view.KeyEvent.KEYCODE_HOME
                )
                val up = android.view.KeyEvent(
                    android.view.KeyEvent.ACTION_UP,
                    android.view.KeyEvent.KEYCODE_HOME
                )
                im.injectInputEvent(down, android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
                im.injectInputEvent(up, android.hardware.input.InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
                true
            } else false
        } catch (e: Exception) {
            Log.w(TAG, "注入 HOME 失败: ${e.javaClass.simpleName}")
            false
        }

        if (ok) true else {
            // 退回：直接让系统回桌面
            am != null && try {
                val home = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                    addCategory(android.content.Intent.CATEGORY_HOME)
                    flags = android.content.Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(home)
                true
            } catch (e2: Exception) {
                Log.w(TAG, "启动桌面失败: ${e2.javaClass.simpleName}")
                false
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "回桌面失败: ${e.javaClass.simpleName} ${e.message}")
        false
    }
}
