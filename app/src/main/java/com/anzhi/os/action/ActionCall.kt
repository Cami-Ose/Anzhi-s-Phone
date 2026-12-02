package com.anzhi.os.action

/* ---- 通话与听觉：打电话、听一次（自 ActionExecutor） ---- */

import android.content.Context
import android.util.Log

private const val TAG = "ActionExecutor"

private fun briefErr(e: Throwable): String {
    val t = e.javaClass.simpleName.ifBlank { "throwable" }
    val m = e.message?.takeIf { it.isNotBlank() } ?: return t
    return "$t: $m"
}

/**
 * 听一次 —— 熄屏之后录一段，回来后可选地把结论落进记忆库。
 *
 * 三条拒绝各不相同，回执里说清是哪一条 —— 「听不成」和「听完不知道是什么」
 * 对她来说是两件事，混成一句她就分不清该不该重试。
 */
internal fun runListen(context: Context, action: AnzhiAction.Listen): Pair<Boolean, String> {
    val clip = com.anzhi.os.hardware.AnzhiMicProbe.listen(context, action.seconds)
        ?: return false to "没听成（屏幕亮着 / 没有录音权限 / 麦克风读不到）。" +
            "屏幕熄了再试；它只在你不看手机的时候听。"

    // 工具结果只能回文字，音频放暂存处 —— 唤醒轮下一条消息会把它带上
    com.anzhi.os.hardware.AnzhiPendingAudio.put(clip.wav, clip.seconds)

    val atMs = System.currentTimeMillis()
    // describe() 没读到位置时返回「未知」—— 那不是位置，别当位置写进记忆
    val where = runCatching {
        com.anzhi.os.hardware.AnzhiLocationProbe.describe()
    }.getOrDefault("").takeIf { it.isNotBlank() && it != "未知" }.orEmpty()

    if (action.conclusion.isBlank()) {
        return true to "听了 ${clip.seconds} 秒（${clip.bytes} 字节），音频跟着下一轮发给你自己听。" +
            "结论还没写 ⇒ 这次不落记忆。听完要写一句你听到什么，否则下次你等于没听。"
    }

    val stored = com.anzhi.os.hardware.AnzhiHearLog.remember(
        context = context,
        conclusion = action.conclusion,
        seconds = clip.seconds,
        atMs = atMs,
        where = where,
    )
    return if (stored) {
        true to "听了 ${clip.seconds} 秒，音频跟着下一轮发给你听；结论已进记忆库：" +
            action.conclusion.take(80)
    } else {
        false to "听了 ${clip.seconds} 秒，音频跟着下一轮发给你听；但结论没落进记忆库" +
            "（网关没配或记忆库没收）。下次唤醒我会不知道这次听过。"
    }
}

/** 拨一通电话 —— `TelecomManager.placeCall`。 */
internal fun placeCall(context: Context, rawNumber: String): Pair<Boolean, String> {
    val separators = " -()./　\t"
    val kept = rawNumber.filter { it !in separators }.trim()
    val number = if (kept.startsWith("+")) {
        "+" + kept.drop(1).filter { c -> c.isDigit() || c == '*' || c == '#' }
    } else {
        kept.filter { c -> c.isDigit() || c == '*' || c == '#' }
    }
    if (number.isEmpty() || number == "+") {
        return false to "拨号失败：号码为空（收到 '$rawNumber'）"
    }

    if (number != kept) {
        val dropped = kept.filter { it != '+' && !it.isDigit() && it != '*' && it != '#' }

        val why = if (dropped.isEmpty()) "多余的 +（只允许开头的国际区号）"
        else "无法处理的内容 '${dropped.take(10)}'"
        return false to "拨号失败：号码里有$why" +
            "（收到 '$rawNumber'）⇒ 只给纯号码，不要带分机/停顿符/文字"
    }

    val tm = context.getSystemService(android.telecom.TelecomManager::class.java)
        ?: return false to "拨号失败：拿不到 TelecomManager"

    return try {
        val uri = android.net.Uri.fromParts("tel", number, null)
        tm.placeCall(uri, android.os.Bundle())

        val masked = if (number.length > 4) "***" + number.takeLast(4) else number

        val rewritten = if (number != rawNumber.trim()) {
            "（按 '$rawNumber' 拨的，已去掉分隔符）"
        } else ""
        Log.i(TAG, "拨号已发出: $masked${if (rewritten.isEmpty()) "" else " 原样='$rawNumber'"}")
        true to "拨号已发出: $masked$rewritten（这只代表发出，接通要看通话状态）"
    } catch (e: SecurityException) {
        Log.w(TAG, "拨号被拒：缺 CALL_PHONE（装机后 pm grant 兜底）")
        false to "拨号被拒：缺 CALL_PHONE 权限（${briefErr(e)}）"
    } catch (e: Exception) {
        Log.w(TAG, "拨号失败: ${briefErr(e)}")
        false to "拨号失败：${briefErr(e)}"
    }
}
