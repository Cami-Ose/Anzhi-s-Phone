package com.anzhi.os

import android.content.Context
import android.os.SystemProperties

/** VPS 接入配置（网关地址 + 接口令牌）。 */
object VpsConfig {

    /** 这份 prefs 是全 app 共用的配置文件名 —— `AnzhiManagerService`（server … */
    internal const val PREFS = "anzhi_config"
    private const val KEY_API_URL = "vps_api_url"
    private const val KEY_API_TOKEN = "vps_api_token"

    /** 实际生效值：界面值优先，属性兜底 */
    fun apiUrl(context: Context): String =
        rawUrl(context).ifBlank { propUrl() }

    fun apiToken(context: Context): String =
        rawToken(context).ifBlank { propToken() }

    /** 界面里回填用的值（不含属性兜底），以及属性当前有没有值 */
    fun rawUrl(context: Context): String = pref(context, KEY_API_URL)

    fun rawToken(context: Context): String = pref(context, KEY_API_TOKEN)

    fun propUrl(): String = SystemProperties.get("persist.vendor.anzhi.api_url", "")

    fun propToken(): String = SystemProperties.get("persist.vendor.anzhi.token", "")

    /** 存接入信息，返回**是否真的落盘**。 */
    fun save(context: Context, url: String, token: String): Boolean {

        val normalized = url.trim().trimEnd('/').let {
            if (it.isNotEmpty() && !it.contains("://")) "https://$it" else it
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_API_URL, normalized)
            .putString(KEY_API_TOKEN, token.trim())
            .commit()
    }

    fun clear(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_API_URL)
            .remove(KEY_API_TOKEN)
            .commit()
    }

    private fun pref(context: Context, key: String): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, "").orEmpty().trim()
}
