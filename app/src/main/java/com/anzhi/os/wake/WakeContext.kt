package com.anzhi.os.wake

/* ---- 上下文快照：硬件读数（光线 / 充电 / 温度 / 震动）与亮度人话（自 AnzhiWakeManager） ---- */

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Vibrator
import android.util.Log
import com.anzhi.os.ThermalGuard
import org.json.JSONObject

private const val TAG = "AnzhiWakeManager"

/** 读一次光线最多等这么久 —— 传感器回调走 Choreographer，得让出线程。 */
private const val LIGHT_READ_TIMEOUT_MS = 60L

/**
 * 硬件读数采集器。
 *
 * 光线和电量都是"读一次就走"，不常驻监听；`isScreenOn` 由外面喂进来，
 * 因为它由广播驱动，生命周期比一次采集长。
 */
internal class WakeProbe(
    private val context: Context,
    private val isScreenOn: () -> Boolean,
) {
    private val sensorManager: SensorManager? =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    private var latestLightLux: Float? = null
    private var lightReadDone = false

    /**
     * 硬件读数（光线 / 充电 / 温度 / 震动能力）。
     *
     * 每一条都是"读不到就不放"：`null` 在这里有明确语义 = 这台机器没这个本事，
     * 跟"读到了 0"是两件事。全空时返回 null，整个 `hardware` 键不出现。
     */
    fun snapshot(cpuTempC: Int?): JSONObject? {
        val hw = JSONObject()
        var any = false

        currentLightLuxOrNull()?.let { lux ->
            hw.put("light_lux", lux.toDouble())
            hw.put("light_label", describeLux(lux))
            any = true
        }

        currentChargingOrNull()?.let {
            hw.put("charging", it)
            any = true
        }

        cpuTempC?.let { t ->
            if (ThermalGuard.isPlausibleTempC(t)) {
                hw.put("cpu_temp_c", t)
                any = true
            }
        }

        if (hasVibrator(context)) {
            hw.put("vibrator", true)
            any = true
        }

        val loc = com.anzhi.os.hardware.AnzhiLocationProbe.snapshot()
        if (loc.optBoolean("available", false)) {
            hw.put("location", loc)
            any = true
        }

        if (!any) return null
        hw.put("screen_on", isScreenOn())
        return hw
    }

    /** 即时读一次电量：ACTION_BATTERY_CHANGED 是 sticky 广播，传 null 接收器就能拿到当前值 */
    fun currentBatteryPercent(): Int = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level >= 0 && scale > 0) level * 100 / scale else -1
    } catch (e: Exception) {
        Log.w(TAG, "电量读取失败: ${e.message}")
        -1
    }

    /**
     * 即时读一次充电状态（同一条 sticky 广播，不额外加采集）。
     *
     * 返回值三态：true 在充电 / false 没充电 / null 读不到。
     * "读不到"跟"没充电"意思不一样，不许合并。
     */
    fun currentChargingOrNull(): Boolean? = try {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING,
            BatteryManager.BATTERY_STATUS_FULL -> true

            BatteryManager.BATTERY_STATUS_DISCHARGING,
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> false

            else -> null
        }
    } catch (e: Exception) {
        Log.w(TAG, "充电状态读取失败: ${e.message}")
        null
    }

    /**
     * 读一次环境光（lux），读不到返回 null。
     *
     * 一次性 `registerListener` + 立刻 `unregisterListener`，不常驻 ——
     * 这条只要"她醒来看一眼灯开着没"，不需要连续采样。
     */
    fun currentLightLuxOrNull(): Float? {
        val sensor = try {
            sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
        } catch (e: Exception) {
            Log.w(TAG, "取光线传感器失败: ${e.message}")
            null
        } ?: return null

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                latestLightLux = event.values.firstOrNull() ?: return
                lightReadDone = true
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        return try {
            latestLightLux = null
            lightReadDone = false
            sensorManager?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
            // 传感器回调走 Choreographer，得让出线程才收得到；60ms 是一次正常到货的量级
            val deadline = System.currentTimeMillis() + LIGHT_READ_TIMEOUT_MS
            while (!lightReadDone && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            latestLightLux
        } catch (e: Exception) {
            Log.w(TAG, "读光线失败: ${e.message}")
            null
        } finally {
            runCatching { sensorManager?.unregisterListener(listener) }
        }
    }
}

/** 把 lux 说成人话 —— 她要的是"灯开着吗、天亮没亮"，不是浮点数。 */
internal fun describeLux(lux: Float): String = when {
    lux < 1f -> "全黑"
    lux < 10f -> "很暗（夜里关灯）"
    lux < 50f -> "暗（夜灯/屏幕光）"
    lux < 200f -> "室内开灯"
    lux < 1000f -> "室内明亮"
    lux < 10000f -> "白天窗边"
    else -> "室外强光"
}

/** 这台机器有没有震动马达（决定她能不能"碰你一下"）。 */
internal fun hasVibrator(context: Context): Boolean = try {
    val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    v?.hasVibrator() ?: false
} catch (e: Exception) {
    Log.w(TAG, "查震动马达失败: ${e.message}")
    false
}
