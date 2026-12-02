package com.anzhi.os.hardware

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Log
import org.json.JSONObject

/**
 * 身体相关的硬件读数（PLAN 第四节 `body`）。
 *
 * **这台机器有什么、没什么，靠问系统，不靠猜。** `capabilities()` 直接把
 * `SensorManager` 给的那份清单交出去 —— 同一型号换了硬件也照样对，
 * 也不用在文档里维护一张写死的表。
 *
 * 心率 / 血氧 / 体温这几样**不在这条线上**：它们要靠戒指（RingConn）走 BLE，
 * 手机自己的传感器读不到。`capabilities()` 里逐个报有 / 没有，
 * 没有就是没有，不给 0、不给占位。
 *
 * 读的是这几样：
 *
 * | 传感器 | 她由此知道 |
 * |---|---|
 * | `TYPE_STEP_COUNTER` | 今天走了多少步（开机以来累计，要自己记基准） |
 * | `TYPE_STEP_DETECTOR` | 刚才那一下是不是在走 |
 * | `TYPE_SIGNIFICANT_MOTION` | 有没有大动作 |
 * | `TYPE_PROXIMITY` | 手机在不在口袋里 |
 *
 * ⚠️ `TYPE_STEP_COUNTER` 的读数是**开机以来累计**，重启归零。
 * 「今天走了多少」必须本机记一个基准（当天零点那次的值），
 * 直接用读数当「今天」会把开机能走的历史全算进去。
 */
object AnzhiBodyProbe {

    private const val TAG = "AnzhiBodyProbe"

    /** 等一个传感器回调的上限。没有就返回 null，不编。 */
    private const val WAIT_MS = 1_500L

    /** 上一次的步数基准（当天零点那一刻的累计值）。 */
    private const val PREFS = "anzhi_body"
    private const val KEY_STEP_BASE = "step_base"
    private const val KEY_STEP_BASE_DAY = "step_base_day"

    /**
     * 这台机器上有的传感器清单。
     *
     * 直接列系统给的那一份 —— 她要问「你能感觉到什么」时，
     * 这比任何一份写死的表都准（同一个型号换了硬件也照样对）。
     */
    fun capabilities(context: Context): JSONObject {
        val out = JSONObject()
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm == null) {
            out.put("available", false)
            out.put("reason", "没有 SENSOR_SERVICE")
            return out
        }
        val list = try {
            sm.getSensorList(Sensor.TYPE_ALL)
        } catch (e: Exception) {
            out.put("available", false)
            out.put("reason", "列传感器失败: ${e.javaClass.simpleName}")
            return out
        }
        out.put("available", true)
        out.put("count", list.size)
        val names = org.json.JSONArray()
        list.map { it.name }.distinct().sorted().forEach { names.put(it) }
        out.put("sensors", names)

        // 这几样是她的「身体」那条线真正用得上的，逐个报有 / 没有
        val flags = JSONObject()
        flags.put("step_counter", has(sm, Sensor.TYPE_STEP_COUNTER))
        flags.put("step_detector", has(sm, Sensor.TYPE_STEP_DETECTOR))
        flags.put("significant_motion", has(sm, Sensor.TYPE_SIGNIFICANT_MOTION))
        flags.put("proximity", has(sm, Sensor.TYPE_PROXIMITY))
        flags.put("light", has(sm, Sensor.TYPE_LIGHT))
        flags.put("heart_rate", has(sm, Sensor.TYPE_HEART_RATE))
        flags.put("pressure", has(sm, Sensor.TYPE_PRESSURE))
        // 这几样是明确要想清楚的：没有就是没有，别在文档里再写一遍「待做」
        flags.put("ambient_temperature", has(sm, Sensor.TYPE_AMBIENT_TEMPERATURE))
        flags.put("relative_humidity", has(sm, Sensor.TYPE_RELATIVE_HUMIDITY))
        // 体温不在这里：Sensor 里没有 TYPE_BODY_TEMPERATURE 这个公开常量（SDK 36 查过全表），
        // 体温走戒指那条 BLE 线，不归手机
        out.put("features", flags)
        return out
    }

    /**
     * 今天走了多少步。
     *
     * 用 `TYPE_STEP_COUNTER`：读数是开机以来的累计，所以本机记一个「当天基准」。
     * 跨天就换基准（当天第一次读到时把当前值写进去，当天步数从 0 起）。
     *
     * @return `{"available":true,"steps":1234}` 或 `{"available":false,"reason":"…"}`
     */
    fun stepsToday(context: Context): JSONObject {
        val raw = readOnce(context, Sensor.TYPE_STEP_COUNTER)
            ?: return notAvailable("这台机器没有计步传感器（TYPE_STEP_COUNTER 读不到）")

        val total = raw.toLong()
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = todayStartMs()
        val savedDay = prefs.getLong(KEY_STEP_BASE_DAY, -1L)
        val savedBase = prefs.getLong(KEY_STEP_BASE, -1L)

        // 换天、或者第一次读 —— 都要重设基准
        if (savedDay != today || savedBase < 0) {
            prefs.edit()
                .putLong(KEY_STEP_BASE, total)
                .putLong(KEY_STEP_BASE_DAY, today)
                .apply()
            return JSONObject().apply {
                put("available", true)
                put("steps", 0)
                put("note", "今天第一次读，基准刚设（累计 $total 步）—— 从现在开始算")
            }
        }

        // 累计值比基准小 = 中间重启过，累计清零了。此时基准作废，从当前值重算。
        if (total < savedBase) {
            Log.w(TAG, "步数累计回落（$savedBase → $total），当天基准重设")
            prefs.edit().putLong(KEY_STEP_BASE, total).apply()
            return JSONObject().apply {
                put("available", true)
                put("steps", 0)
                put("note", "手机重启过，累计值归零 —— 今天重启之前的步数没留下")
            }
        }

        return JSONObject().apply {
            put("available", true)
            put("steps", total - savedBase)
        }
    }

    /** `TYPE_PROXIMITY`：贴脸(0) / 不贴。用来判断「揣在兜里没」。 */
    fun proximity(context: Context): JSONObject {
        val v = readOnce(context, Sensor.TYPE_PROXIMITY)
            ?: return notAvailable("这台机器没有距离传感器")
        val covered = v < 1f
        return JSONObject().apply {
            put("available", true)
            put("near", covered)
            put("raw", v.toDouble())
        }
    }

    // ── 读数 ──

    /**
     * 一次性读一个传感器，读不到返回 null。
     *
     * 立刻 register 立刻 unregister：这条只要「此刻的值」，
     * 不常驻（常驻会一起吃电，而且计步类传感器本来就该由系统自己记）。
     */
    private fun readOnce(context: Context, type: Int): Float? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return null
        val sensor = try {
            sm.getDefaultSensor(type)
        } catch (e: Exception) {
            Log.w(TAG, "取传感器 $type 失败: ${e.javaClass.simpleName}")
            null
        } ?: return null

        var value: Float? = null
        val latch = java.util.concurrent.CountDownLatch(1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (value == null) {
                    value = event.values.firstOrNull()
                    latch.countDown()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        return try {
            // SENSOR_DELAY_FASTEST：只要一个值，越早给越好
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST)
            latch.await(WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            value
        } catch (e: Exception) {
            Log.w(TAG, "读传感器 $type 失败: ${e.javaClass.simpleName}")
            null
        } finally {
            runCatching { sm.unregisterListener(listener) }
        }
    }

    private fun has(sm: SensorManager, type: Int): Boolean = try {
        sm.getDefaultSensor(type) != null
    } catch (e: Exception) {
        false
    }

    private fun todayStartMs(): Long {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun notAvailable(reason: String): JSONObject = JSONObject().apply {
        put("available", false)
        put("reason", reason)
    }
}
