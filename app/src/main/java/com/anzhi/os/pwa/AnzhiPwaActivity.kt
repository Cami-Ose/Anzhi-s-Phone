package com.anzhi.os.pwa

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import com.anzhi.os.VpsConfig

/**
 * 七个 PWA 共用的那一个壳（PLAN 第五节）。
 *
 * 记账 · 音乐 · 信箱 · sex · steam · switch · food —— 它们只是「有图标能直达」，
 * 读不到短信、调不了通话。这是 PWA 的边界，也是它们该待的位置。
 *
 * 页面全在 VPS 的 `/box/<页>/` 下，所以这个壳**不打包任何前端资源** ——
 * 改页面不用重编 APK（G12 下这一点最要紧）。
 *
 * 怎么进来：`AnzhiPwaActivity.open(context, "music")`。
 * 页名是白名单里的七个之一，别的一律不开 —— 免得哪天从别处传进来一个任意 URL。
 */
class AnzhiPwaActivity : android.app.Activity() {

    companion object {
        private const val TAG = "AnzhiPwa"

        /** 七个页，跟 PLAN 第五节那张表一一对应。 */
        internal val PAGES = setOf("ledger", "music", "mail", "sex", "steam", "switch", "food")

        /** 页面标题（抽屉/角标上显示的名字）。 */
        internal val TITLES = mapOf(
            "ledger" to "记账",
            "music" to "音乐",
            "mail" to "信箱",
            "sex" to "sex",
            "steam" to "steam",
            "switch" to "switch",
            "food" to "food",
        )

        /**
         * 抽屉里的虚拟包名：`com.anzhi.pwa.<页>`。
         *
         * 抽屉那套是按 `packageName` 走的（`AppItem.packageName` → `getLaunchIntentForPackage`），
         * 七个 PWA 不是已装的 App，所以给它们留一段自己的名字。
         * `launchFromDrawer()` 认这一段，别的一段都不碰 —— 免得把正常的 App 抢走。
         */
        private const val DRAWER_PREFIX = "com.anzhi.pwa."

        /** 抽屉里显示的七项，顺序跟 PLAN 第五节那张表一致。 */
        internal fun drawerEntries(): List<Pair<String, String>> =
            listOf("ledger", "music", "mail", "sex", "steam", "switch", "food")
                .map { (DRAWER_PREFIX + it) to (TITLES[it] ?: it) }

        /** 这个包名是不是我们七个之一。 */
        internal fun isDrawerPackage(pkg: String): Boolean =
            pkg.trim().startsWith(DRAWER_PREFIX) &&
                pkg.trim().removePrefix(DRAWER_PREFIX).lowercase() in PAGES

        /** 抽屉点了某个包名：是我们的就开壳，不是就返回 false 让调用方按普通 App 处理。 */
        internal fun launchFromDrawer(context: Context, pkg: String): Boolean {
            if (!isDrawerPackage(pkg)) return false
            val page = pkg.trim().removePrefix(DRAWER_PREFIX).lowercase()
            return open(context, page)
        }

        /** 开一页。页名不在白名单就当作没这回事，返回 false 让调用方知道。 */
        fun open(context: Context, page: String): Boolean {
            val p = page.trim().lowercase()
            if (p !in PAGES) {
                Log.w(TAG, "不开「$page」：不在七页白名单里（$PAGES）")
                return false
            }
            return try {
                context.startActivity(
                    Intent(context, AnzhiPwaActivity::class.java).apply {
                        putExtra(EXTRA_PAGE, p)
                        // 从抽屉/桌面直接进来，别在安知的历史栈里叠着
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                true
            } catch (e: Exception) {
                Log.w(TAG, "开 $p 失败: ${e.javaClass.simpleName} ${e.message}")
                false
            }
        }

        const val EXTRA_PAGE = "anzhi_pwa_page"

        /** 音乐页 —— 只有它会跟灵动岛桥接。 */
        internal const val PAGE_MUSIC = "music"
    }

    private var webView: WebView? = null

    /** 这一次开的是哪一页，`onDestroy` 要用它决定收不收音乐桥。 */
    private var pageOpened: String = ""

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val page = (intent?.getStringExtra(EXTRA_PAGE) ?: "").trim().lowercase()
        if (page !in PAGES) {
            Log.w(TAG, "页名「$page」不合法，直接关掉")
            finish()
            return
        }
        pageOpened = page
        title = TITLES[page] ?: page

        val base = VpsConfig.apiUrl(this).trim().trimEnd('/')
        if (base.isBlank()) {
            showMessage("还没配网关地址 —— 去设置里填上再来")
            return
        }
        val url = "$base/box/$page/"

        // 页面里那条 pwa-install.js 认 UA 后缀 `Enzosphere/` 就当成「已经在壳里」，
        // 不再弹「装到主屏幕」。我们就是壳，所以带上这个标记 ——
        // 这样 VPS 侧一行都不用改（那 10 个页面共用同一份安装引导）。
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.WHITE)
            val baseUa = settings.userAgentString
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                textZoom = 100
                // 这七个页是给浏览器用的，不需要碰本机文件
                allowFileAccess = false
                allowContentAccess = false
                userAgentString = "$baseUa Enzosphere/anzhi"
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val u = request.url?.toString() ?: return false
                    // 只在这个网关的 /box/ 里转；点了外链就交给系统浏览器
                    return if (u.startsWith("$base/box/")) {
                        false
                    } else {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, request.url))
                        }
                        true
                    }
                }
            }
            loadUrl(url)
            Log.i(TAG, "打开 $page: $url")
        }
        webView = wv
        root.addView(wv)
        setContentView(root)

        if (page == PAGE_MUSIC) {
            com.anzhi.os.AnzhiIslandFeeds.attachPlayer(this, wv)
        }
    }

    /** 配置缺失这种问题，用一句人话挡在屏幕上，别给白屏。 */
    private fun showMessage(msg: String) {
        setContentView(TextView(this).apply {
            text = msg
            textSize = 16f
            setPadding(48, 96, 48, 96)
            setTextColor(Color.parseColor("#3c4043"))
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 返回键：页里还能退就往页里退，退到头了才关这个壳
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            val wv = webView
            if (wv != null && wv.canGoBack()) {
                wv.goBack()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        if (pageOpened == PAGE_MUSIC) {
            com.anzhi.os.AnzhiIslandFeeds.detachPlayer()
        }
        // 不销毁的话 WebView 会把音频/定时器留在后台
        runCatching {
            webView?.apply {
                loadUrl("about:blank")
                stopLoading()
                destroy()
            }
        }
        webView = null
        super.onDestroy()
    }
}
