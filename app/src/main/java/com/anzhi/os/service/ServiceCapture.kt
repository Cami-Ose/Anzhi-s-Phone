package com.anzhi.os.service

/* ---- 抓屏内容：读 UI 树 → 抽条目 → 递上去（自 AnzhiManagerService） ---- */

import android.content.Context
import android.util.Log

private const val TAG = "AnzhiManagerService"

/**
 * 抓当前屏幕上的文字内容并递到网关。
 *
 * 不是截图 —— 读的是无障碍给的语义 UI 树，抽成条目再上传。屏幕上若有密码框，
 * `uiTreeToItem` 会整份丢掉：宁可这一条不抓。
 *
 * @return (是否成功, 给她看的说明)
 */
internal fun captureScreen(ctx: Context): Pair<Boolean, String> {
    val tree = try {
        com.anzhi.os.AnzhiAccessibility.instance?.getUITreeCompact()
    } catch (e: Exception) {
        Log.w(TAG, "抓 UI 树失败: ${e.javaClass.simpleName} ${e.message}")
        null
    }
    if (tree == null || tree.has("error")) {
        return false to "读不到当前屏幕（无障碍没连上，或这个界面是自绘控件）"
    }

    val item = com.anzhi.os.capture.AnzhiCaptureUploader.uiTreeToItem(tree)
        ?: return when {
            !com.anzhi.os.capture.AnzhiCaptureUploader.isAllowedPackage(tree.optString("app", "")) ->
                false to "这个 App（${tree.optString("app", "")}）不抓"
            else -> false to "屏幕上没有可抓的文字（或出现了密码框，整份已跳过）"
        }

    val stored = com.anzhi.os.capture.AnzhiCaptureUploader.upload(ctx, listOf(item))
    return when {
        stored > 0 -> {
            com.anzhi.os.AnzhiManagerService.sharedAuditLog
                ?.log("capture_screen", "pkg=${item.optString("package", "")}")
            true to "已抓并递上去：${item.optString("package", "")}"
        }
        stored == 0 -> false to "递上去了但网关一条都没收（多半是被拦了）"
        else -> false to "没递成：网关地址/令牌为空，或网络不通"
    }
}
