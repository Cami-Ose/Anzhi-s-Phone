package com.anzhi.os.service

/* ---- 打开七个小盒子页面（自 AnzhiManagerService） ---- */

import android.content.Context

/**
 * 打开七个 PWA 里的一个。
 *
 * 页名走 `AnzhiPwaActivity.PAGES` 白名单，不在里面的如实报失败 ——
 * 这七个只是「有图标能直达」，不是任意 URL 的入口。
 *
 * @param page 页名（大小写不敏感）；空字符串表示没给
 */
internal fun openPwaPage(ctx: Context, page: String): Pair<Boolean, String> {
    val name = page.trim().lowercase()
    val pages = com.anzhi.os.pwa.AnzhiPwaActivity.PAGES.sorted().joinToString("/")
    if (name.isEmpty()) {
        return false to "open_pwa 缺少 page（可用：$pages）"
    }
    val ok = com.anzhi.os.pwa.AnzhiPwaActivity.open(ctx, name)
    return if (ok) {
        com.anzhi.os.AnzhiManagerService.sharedAuditLog?.log("open_pwa", "page=$name")
        true to "打开: $name"
    } else {
        false to "不认识的页「$name」（只有七个：$pages）"
    }
}
