package com.anzhi.os

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log

/** 唤醒闹钟的清单级兜底接收器。 */
class AnzhiWakeAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AnzhiWakeManager.ACTION_WAKE_ALARM) return
        Log.i("AnzhiWakeAlarmReceiver", "唤醒闹钟到点，兜底请求拉起管理服务（服务已在则幂等空转）")
        try {
            context.startForegroundService(Intent(context, AnzhiManagerService::class.java))
        } catch (e: Exception) {
            Log.e("AnzhiWakeAlarmReceiver", "重新拉起管理服务失败: ${e.message}")
        }
    }
}

/** 开机自启接收器。 */
class AnzhiBootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AnzhiBootReceiver"
        private const val ACCESSIBILITY_SERVICE = "com.anzhi.os/.AnzhiAccessibility"
        private const val NOTIFICATION_ASSISTANT = "com.anzhi.os/.AnzhiNotificationAssistant"
        private const val ASSISTANT_ACTIVITY = "com.anzhi.os/.chat.AnzhiChatActivity"
        private const val PREF_PROVISION = "anzhi_provision"

        /** 三个取证键：各记"最后一次检查/补齐该槽位的时刻"。 */
        private const val KEY_ACCESSIBILITY_SEEDED = "accessibility_checked_at"
        private const val KEY_NOTIF_ASSISTANT_SEEDED = "notification_assistant_checked_at"
        private const val KEY_ASSISTANT_SEEDED = "assistant_slot_checked_at"

        /** Settings.Secure 旋钮：1（默认）= 允许把被清掉的无障碍槽位补回来；0 = 一次都不许补。 */
        const val A11Y_SELFHEAL = "anzhi_a11y_selfheal"
        private const val A11Y_SELFHEAL_DEFAULT = 1

        private const val LONG_PRESS_POWER_ASSISTANT = 5

        private const val KEY_CHORD_GLOBAL_ACTIONS = 2

        /** 无障碍槽位的播种与自愈：开机和管理服务启动都会走一次。 */
        fun healAccessibilitySlot(context: Context) {
            val prefs = context.getSharedPreferences(PREF_PROVISION, Context.MODE_PRIVATE)
            try {
                val resolver = context.contentResolver
                if (Settings.Secure.getInt(resolver, A11Y_SELFHEAL, A11Y_SELFHEAL_DEFAULT) == 0) {
                    Log.i(TAG, "无障碍自愈已被旋钮 $A11Y_SELFHEAL=0 关掉，本轮不补")
                    return
                }
                val current = Settings.Secure.getString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                if (current.contains(ACCESSIBILITY_SERVICE)) {

                    prefs.edit().putLong(KEY_ACCESSIBILITY_SEEDED, System.currentTimeMillis()).apply()
                    Log.i(TAG, "无障碍槽位已在，本轮无需补（$ACCESSIBILITY_SERVICE）")
                    return
                }
                val enabled = if (current.isEmpty()) {
                    ACCESSIBILITY_SERVICE
                } else {
                    "$current:$ACCESSIBILITY_SERVICE"
                }

                val slotOk = Settings.Secure.putString(
                    resolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    enabled
                )
                val enabledOk = Settings.Secure.putInt(
                    resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1
                )
                if (slotOk && enabledOk) {

                    prefs.edit().putLong(KEY_ACCESSIBILITY_SEEDED, System.currentTimeMillis()).apply()
                    Log.i(TAG, "无障碍槽位缺失，已补回: $enabled")
                } else {
                    Log.e(TAG, "无障碍槽位补回失败: putString=$slotOk putInt=$enabledOk" +
                        " —— 检查 privapp allowlist 的 WRITE_SECURE_SETTINGS")
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "无障碍槽位写入被拒——检查 privapp allowlist 是否有 WRITE_SECURE_SETTINGS: ${e.message}")
            }
        }
    }

    /** 开机链的每一步都单独兜：一步失败不能让后面的步骤全部跳过 */
    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Log.e(TAG, "开机播种 $name 失败（继续下一步）: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            Log.i(TAG, "收到 BOOT_COMPLETED，拉起 AnzhiManagerService")

            step("healAccessibilitySlot") { healAccessibilitySlot(context) }
            step("seedNotificationAssistant") { seedNotificationAssistant(context) }
            step("seedAssistantSlot") { seedAssistantSlot(context) }
            step("seedPowerButtonLongPress") { seedPowerButtonLongPress(context) }
            val serviceIntent = Intent(context, AnzhiManagerService::class.java)

            try {
                context.startForegroundService(serviceIntent)
            } catch (e: Exception) {
                Log.e(TAG, "拉起 AnzhiManagerService 失败（开机流程继续）: " +
                    "${e.javaClass.simpleName}: ${e.message}")
            }

            // 锁屏整在 SystemUI 里（ROM 侧默认开），开机不在这里拉任何界面。
        }
    }

    /** 通知助理槽位播种。 */
    private fun seedNotificationAssistant(context: Context) {
        seedSecureIfMissing(
            context,
            KEY_NOTIF_ASSISTANT_SEEDED,
            Settings.Secure.ENABLED_NOTIFICATION_ASSISTANT,
            NOTIFICATION_ASSISTANT,
            "通知助理"
        )
    }

    /** 长按电源键 → 安知聊天（README §一 / §二 / §十一 的原始设计）里的**槽位**那半边。 */
    private fun seedAssistantSlot(context: Context) {
        seedSecureIfMissing(
            context,
            KEY_ASSISTANT_SEEDED,
            Settings.Secure.ASSISTANT,
            ASSISTANT_ACTIVITY,
            "助理槽位"
        )
    }

    /** 长按电源键 → 安知聊天里的**手势路由**那半边缺口）。 */
    private fun seedPowerButtonLongPress(context: Context) {
        try {
            val resolver = context.contentResolver
            val current = Settings.Global.getInt(resolver, Settings.Global.POWER_BUTTON_LONG_PRESS, -1)
            if (current != -1) {
                Log.i(TAG, "长按电源行为已有值（$current），不覆盖")
                return
            }
            val longPressOk = Settings.Global.putInt(
                resolver,
                Settings.Global.POWER_BUTTON_LONG_PRESS,
                LONG_PRESS_POWER_ASSISTANT
            )
            val chordOk = Settings.Global.putInt(
                resolver,
                Settings.Global.KEY_CHORD_POWER_VOLUME_UP,
                KEY_CHORD_GLOBAL_ACTIONS
            )
            if (!longPressOk || !chordOk) {
                Log.e(TAG, "长按电源相关键写入失败: " +
                    "POWER_BUTTON_LONG_PRESS=$longPressOk KEY_CHORD_POWER_VOLUME_UP=$chordOk" +
                    " —— 检查 WRITE_SECURE_SETTINGS")
            }

            val seeded = Settings.Global.getInt(
                resolver, Settings.Global.POWER_BUTTON_LONG_PRESS, -1
            )
            val chordSeeded = Settings.Global.getInt(
                resolver, Settings.Global.KEY_CHORD_POWER_VOLUME_UP, -1
            )
            if (seeded == LONG_PRESS_POWER_ASSISTANT && chordSeeded == KEY_CHORD_GLOBAL_ACTIONS) {
                Log.i(TAG, "已播种长按电源行为: 5=ASSISTANT，电源+音量上=2=电源菜单")
            } else {
                Log.e(TAG, "长按电源行为播种没生效：写 $LONG_PRESS_POWER_ASSISTANT/$KEY_CHORD_GLOBAL_ACTIONS，" +
                    "回读 $seeded/$chordSeeded —— 检查 WRITE_SECURE_SETTINGS")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "长按电源行为播种被拒——检查 WRITE_SECURE_SETTINGS: ${e.message}")
        }
    }

    /** 播种 Settings.Secure 的通用件：**每次都检查，缺了才补**。 */
    private fun seedSecureIfMissing(
        context: Context,
        flagKey: String,
        settingName: String,
        value: String,
        label: String
    ) {
        val prefs = context.getSharedPreferences(PREF_PROVISION, Context.MODE_PRIVATE)
        try {
            val current = Settings.Secure.getString(context.contentResolver, settingName)
            if (!current.isNullOrEmpty()) {

                Log.i(TAG, "$label 已有值（$current），不覆盖")
                prefs.edit().putLong(flagKey, System.currentTimeMillis()).apply()
                return
            }
            val ok = Settings.Secure.putString(context.contentResolver, settingName, value)
            if (ok) {
                prefs.edit().putLong(flagKey, System.currentTimeMillis()).apply()
                Log.i(TAG, "已播种$label: $value")
            } else {

                Log.e(TAG, "$label 播种没写进去（putString=false）—— 检查 WRITE_SECURE_SETTINGS")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "$label 播种被拒——检查 WRITE_SECURE_SETTINGS: ${e.message}")
        }
    }
}
