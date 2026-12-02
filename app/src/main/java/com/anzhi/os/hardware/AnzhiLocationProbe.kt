package com.anzhi.os.hardware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 位置采集：**按距离采点，不按时间**（PLAN 第四节）。
 *
 * 这是省电的关键 —— 走路自然稀疏、开车自然变密、室内完全不动就一个点都不采。
 * 现有地图的揭开半径是 260 米、格子 120 米，所以 100 米一个点路画得清楚，再密是浪费。
 *
 * | 场景 | 多久一个点 |
 * |---|---|
 * | 静止 | 不采（靠 `minDistance` 门槛，动了才有回调） |
 * | 步行 5 km/h | ~90 秒 |
 * | 车载 60 km/h | ~7 秒 |
 *
 * ⚠️ 只用 `LocationManager`，不用 Google Play Services 的 FusedLocation ——
 * 这台机器是纯 AOSP，没有 GMS。
 */
object AnzhiLocationProbe {

    private const val TAG = "AnzhiLocationProbe"

    /** 移动 100 米采一个点。 */
    const val MIN_DISTANCE_M = 100f
    /** 最长 2 分钟必给一个回调（哪怕没动）—— 用来判「还活着」，不是用来采点。 */
    private const val MIN_TIME_MS = 120_000L

    /** 速度分档（km/h），判走路 / 跑步 / 车载。 */
    private const val SPEED_WALK_MAX = 7f
    private const val SPEED_RUN_MAX = 20f

    /** 存最近几个点，够安知判断「在干什么」就行。 */
    private const val MAX_RECENT = 8

    private val recent = ArrayDeque<Location>()
    private var lastStored: Location? = null

    /** 连续多久没有新点算「静止」。 */
    private const val STILL_MS = 120_000L
    private var lastMoveAt = 0L

    @Volatile
    var lastLocation: Location? = null
        private set

    /** 落本机库用（PLAN 第四节 map：本机先攒，递不递另说）。 */
    @Volatile
    private var store: com.anzhi.os.action.AnzhiLocalStore? = null

    /**
     * 开始被动跟随位置。系统签名 + 后台定位权限下不弹框。
     *
     * @return false 表示没权限或定位服务关着 —— **如实返回，不假装在采**
     */
    fun start(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return false

        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "没有 ACCESS_FINE_LOCATION，不采")
            return false
        }
        val provider = when {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            else -> {
                Log.w(TAG, "定位服务没开")
                return false
            }
        }

        return try {
            lm.requestLocationUpdates(
                provider, MIN_TIME_MS, MIN_DISTANCE_M, listener, Looper.getMainLooper()
            )
            store = com.anzhi.os.action.AnzhiLocalStore.of(context)
            Log.i(TAG, "位置采集开始（100 米一个点，provider=$provider）")
            true
        } catch (e: Exception) {
            Log.w(TAG, "起不来: ${e.javaClass.simpleName} ${e.message}")
            false
        }
    }

    fun stop(context: Context) {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return
        try {
            lm.removeUpdates(listener)
        } catch (e: Exception) {
            Log.d(TAG, "停不下来: ${e.message}")
        }
        store = null
    }

    private val listener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            onNewLocation(loc)
        }

        // 这几个在 android.jar 里都是 default 方法，不 override 也有默认实现；
        // 留着是为了以后要记 provider 掉线时有个落点。
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private fun onNewLocation(loc: Location) {
        val prev = lastStored
        // 同一个点反复来不算「动了」
        if (prev != null && prev.distanceTo(loc) < MIN_DISTANCE_M * 0.9f) {
            return
        }
        lastStored = loc
        lastLocation = loc
        lastMoveAt = android.os.SystemClock.elapsedRealtime()

        while (recent.size >= MAX_RECENT) recent.removeFirst()
        recent.addLast(loc)

        // 已经抽稀过的点才走到这儿；写库失败不影响采集
        store?.addTrackPoint(
            atMs = loc.time,
            lat = loc.latitude,
            lng = loc.longitude,
            speedKmh = speedOf(loc)?.toDouble(),
        )
    }

    /**
     * 当前状态：`静止` / `步行` / `跑步` / `车载`，以及点。
     *
     * 速度优先用 `Location.getSpeed()`；拿不到才用相邻两点算 ——
     * 这两个在 GPS 刚定位时有差别，前者是 0，后者可能乱跳。
     */
    fun snapshot(): JSONObject {
        val out = JSONObject()
        val loc = lastLocation
        if (loc == null) {
            out.put("available", false)
            return out
        }
        out.put("available", true)
        out.put("lat", round6(loc.latitude))
        out.put("lng", round6(loc.longitude))

        val speedKmh = speedOf(loc)
        if (speedKmh != null) out.put("speed_kmh", round1(speedKmh))
        out.put("state", stateOf(speedKmh))

        if (loc.hasAccuracy()) out.put("accuracy_m", round1(loc.accuracy))
        out.put("age_s", ((System.currentTimeMillis() - loc.time) / 1000).coerceAtLeast(0))
        return out
    }

    /** 最近几个点，给她看「这趟从哪到哪」。 */
    fun recentPoints(limit: Int = MAX_RECENT): JSONArray {
        val out = JSONArray()
        val list = recent.toList().takeLast(limit)
        for (l in list) {
            out.put(JSONObject().apply {
                put("lat", round6(l.latitude))
                put("lng", round6(l.longitude))
                put("t", l.time / 1000)
            })
        }
        return out
    }

    /**
     * 进上下文的**一句话**，不是一串坐标 —— 她要的是「人在哪、在干什么」，
     * 不是一个经纬度让她自己算。
     */
    fun describe(): String {
        val loc = lastLocation ?: return "未知"
        val speed = speedOf(loc)
        val state = stateOf(speed)
        val kb = StringBuilder(state)
        if (speed != null && speed >= 1f) {
            kb.append("（${round1(speed)} km/h）")
        }
        val ageS = ((System.currentTimeMillis() - loc.time) / 1000).coerceAtLeast(0)
        kb.append("，${describeAge(ageS)}")
        return kb.toString()
    }

    private fun describeAge(seconds: Long): String = when {
        seconds < 60 -> "刚采到"
        seconds < 600 -> "${seconds / 60} 分钟前的点"
        seconds < 3600 -> "半小时以上之前的点"
        else -> "很久没动了"
    }

    private fun stateOf(speedKmh: Float?): String {
        // 两个条件都要满足才算静止：速度接近 0 **且** 确实一阵子没挪窝。
        // 只看速度的话，隧道里、刚启动时都会被误判成静止。
        val sinceMove = android.os.SystemClock.elapsedRealtime() - lastMoveAt
        if ((speedKmh == null || speedKmh < 1f) && sinceMove >= STILL_MS) return "静止"
        return when {
            speedKmh == null -> "移动中"
            speedKmh < SPEED_WALK_MAX -> "步行"
            speedKmh < SPEED_RUN_MAX -> "跑步"
            else -> "车载"
        }
    }

    private fun speedOf(loc: Location): Float? {
        // getSpeed() 在部分 provider 上恒为 0，用它之前先看 hasSpeed()
        if (loc.hasSpeed() && loc.speed > 0f) return loc.speed * 3.6f
        val prev = recent.toList().let { if (it.size >= 2) it[it.size - 2] else null } ?: return null
        val dt = (loc.time - prev.time) / 1000.0
        if (dt <= 0.5) return null
        val meters = prev.distanceTo(loc).toDouble()
        return (meters / dt * 3.6).toFloat()
    }

    private fun round6(v: Double): Double = Math.round(v * 1e6) / 1e6
    private fun round1(v: Float): Double = Math.round(v * 10.0) / 10.0
}
