package com.anzhi.os

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log
import java.util.Calendar

/** 安知智能抽屉 — App 分类与时间分组数据提供者。 */
class AnzhiDrawerProvider(private val context: Context) {

    companion object {
        private const val TAG = "AnzhiDrawerProvider"

        // ── 分类 key，对应时间段显示组 ──
        const val GROUP_TOOLS = "tools"           
        const val GROUP_SOCIAL = "social"         
        const val GROUP_WORK = "work"             
        const val GROUP_ENTERTAINMENT = "entertainment"  
        const val GROUP_MEDIA = "media"           
        const val GROUP_GAMES = "games"           
        const val GROUP_OTHER = "other"           

        // ── 包名关键词 → 分类映射 ──
        private val CATEGORY_RULES = listOf(

            CategoryRule(GROUP_TOOLS, listOf(
                "calculator", "calendar", "clock", "file", "settings",
                "camera", "torch", "flashlight", "note", "notes", "keep",
                "scan", "pdf", "printer", "vpn", "clean", "manager",
                "browser", "chrome", "firefox", "edge", "opera"
            )),

            CategoryRule(GROUP_SOCIAL, listOf(
                "wechat", "tencent.mm", "messenger", "whatsapp", "telegram",
                "signal", "discord", "slack", "line", "kakao", "viber",
                "qq", "weibo", "twitter", "xiaohongshu", "zhihu", "douban",
                "tieba", "facebook", "instagram", "snapchat", "reddit"
            )),

            CategoryRule(GROUP_WORK, listOf(
                "mail", "gmail", "outlook", "docs", "sheets", "slides",
                "drive", "dropbox", "onedrive", "notion", "evernote",
                "todo", "task", "calendar", "meet", "zoom", "teams",
                "dictionary", "translate", "duolingo", "course", "learn",
                "wps", "office", "excel", "word", "ppt"
            )),

            CategoryRule(GROUP_MEDIA, listOf(
                "youtube", "bilibili", "tiktok", "douyin", "kuaishou",
                "netflix", "spotify", "music", "video", "player",
                "podcast", "radio", "tv", "movie", "anime", "iqiyi",
                "youku", "tencent.video", "qqmusic", "netease"
            )),

            CategoryRule(GROUP_GAMES, listOf(
                "game", "genshin", "honkai", "pubg", "arena", "puzzle",
                "chess", "card", "moba", "rpg", "gaming", "arcade",
                "pokemon", "minecraft", "roblox", "candy", "clash"
            )),

            CategoryRule(GROUP_ENTERTAINMENT, listOf(
                "shop", "taobao", "jingdong", "pinduoduo", "amazon",
                "alibaba", "ebay", "walmart", "food", "delivery",
                "meituan", "eleme", "didi", "uber", "travel", "hotel",
                "book", "read", "novel", "comic", "manga", "kindle",
                "news", "sport", "fitness", "health", "weather"
            ))
        )
    }

    // ── 内部缓存 ──

    private val packageManager = context.packageManager

    /** 已安装可启动 App 列表（不含系统 App） */
    private var installedApps: List<AppEntry>? = null

    private var lastRefreshTime: Long = 0L

    private val cacheValidMs = 5 * 60 * 1000L

    // ── 公开 API ──

    /** 强制刷新 App 列表（新 App 安装后调用）。 */
    fun refresh() {
        installedApps = null
        lastRefreshTime = 0L
    }

    /** 给 Compose 抽屉用的列表，顺序即 [buildGroups] 的组顺序（常用/时段优先在后）。 */
    fun orderedAppsForUi(): List<AppEntry> =
        buildGroups(getInstalledApps(), getCurrentTimePeriod()).flatMap { it.apps }

    // ── 内部：App 列表 ──

    /** 获取已安装可启动 App 列表，5 分钟缓存。 */
    private fun getInstalledApps(): List<AppEntry> {
        val now = System.currentTimeMillis()
        val cached = installedApps

        if (cached != null && (now - lastRefreshTime) < cacheValidMs) {
            return cached
        }

        val apps = mutableListOf<AppEntry>()

        try {
            val mainIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }

            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    mainIntent,
                    android.content.pm.PackageManager.ResolveInfoFlags.of(
                        android.content.pm.PackageManager.MATCH_ALL.toLong()
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(
                    mainIntent,
                    android.content.pm.PackageManager.MATCH_ALL
                )
            }

            for (ri in resolveInfos) {
                val pkg = ri.activityInfo.packageName
                val label = ri.loadLabel(packageManager).toString()

                if (pkg == context.packageName) continue

                val appInfo = ri.activityInfo.applicationInfo
                if ((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0) {

                    if (!isEssentialSystemApp(pkg)) continue
                }

                apps.add(AppEntry(
                    packageName = pkg,
                    name = label,
                    category = classifyApp(pkg)
                ))
            }

            apps.sortBy { it.name.lowercase() }

        } catch (e: Exception) {
            Log.e(TAG, "获取 App 列表异常: ${e.message}", e)
        }

        installedApps = apps
        lastRefreshTime = now

        Log.d(TAG, "已加载 ${apps.size} 个 App")
        return apps
    }

    /** 判断系统 App 是否属于「必须保留」的。 */
    private fun isEssentialSystemApp(pkg: String): Boolean {
        val essential = listOf(
            "com.android.dialer",       
            "com.android.contacts",     
            "com.android.mms",          
            "com.android.camera",       
            "com.android.gallery3d",    
            "com.android.settings",     
            "com.android.chrome",       
            "com.android.calendar",     
            "com.android.deskclock",    
            "com.google.android.apps.maps",       
            "com.google.android.apps.photos",     
            "com.google.android.gm",              
            "com.google.android.youtube",         
            "com.google.android.apps.docs",       
            "com.google.android.keep"             
        )
        return pkg in essential
    }

    // ── 内部：分类 ──

    /** 根据包名关键词匹配分类。 */
    private fun classifyApp(packageName: String): String {
        val lower = packageName.lowercase()
        for (rule in CATEGORY_RULES) {
            for (keyword in rule.keywords) {
                if (keyword in lower) return rule.category
            }
        }
        return GROUP_OTHER
    }

    // ── 内部：分组 ──

    /** 根据时间段构建显示分组。 */
    private fun buildGroups(
        apps: List<AppEntry>,
        timePeriod: String
    ): List<GroupEntry> {
        val isDaytime = timePeriod == "day"

        val byCategory: Map<String, List<AppEntry>> = apps.groupBy { it.category }

        val groups = mutableListOf<GroupEntry>()

        val otherApps = byCategory[GROUP_OTHER] ?: emptyList()
        if (otherApps.isNotEmpty()) {
            groups.add(GroupEntry(GROUP_OTHER, "其他", otherApps))
        }

        if (isDaytime) {

            addGroupIfNotEmpty(groups, GROUP_TOOLS, "工具", byCategory)
            addGroupIfNotEmpty(groups, GROUP_SOCIAL, "社交", byCategory)
            addGroupIfNotEmpty(groups, GROUP_WORK, "工作学习", byCategory)
            addGroupIfNotEmpty(groups, GROUP_MEDIA, "影音", byCategory)
            addGroupIfNotEmpty(groups, GROUP_ENTERTAINMENT, "娱乐生活", byCategory)
            addGroupIfNotEmpty(groups, GROUP_GAMES, "游戏", byCategory)
        } else {

            addGroupIfNotEmpty(groups, GROUP_ENTERTAINMENT, "娱乐生活", byCategory)
            addGroupIfNotEmpty(groups, GROUP_MEDIA, "影音", byCategory)
            addGroupIfNotEmpty(groups, GROUP_GAMES, "游戏", byCategory)
            addGroupIfNotEmpty(groups, GROUP_SOCIAL, "社交", byCategory)
            addGroupIfNotEmpty(groups, GROUP_TOOLS, "工具", byCategory)
            addGroupIfNotEmpty(groups, GROUP_WORK, "工作学习", byCategory)
        }

        return groups
    }

    private fun addGroupIfNotEmpty(
        groups: MutableList<GroupEntry>,
        key: String,
        label: String,
        byCategory: Map<String, List<AppEntry>>
    ) {
        val apps = byCategory[key]
        if (apps != null && apps.isNotEmpty()) {
            groups.add(GroupEntry(key, label, apps))
        }
    }

    /** 获取当前时间段标识。 */
    private fun getCurrentTimePeriod(): String {
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        return if (hour in 6..17) "day" else "night"
    }

    // ── 数据类 ──

    data class AppEntry(
        val packageName: String,
        val name: String,
        val category: String
    )

    data class GroupEntry(
        val key: String,
        val label: String,
        val apps: List<AppEntry>
    )

    data class CategoryRule(
        val category: String,
        val keywords: List<String>
    )
}
