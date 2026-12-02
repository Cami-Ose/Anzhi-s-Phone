package com.anzhi.os

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executor

/** 温度自适应降级阀门 —— ：Tensor G1 高温降频 → ANR 看门狗猎杀。 */
class ThermalGuard(
    private val context: Context,
    private val scope: CoroutineScope,
    private val pollIntervalMs: Long = 30_000L  
) {
    companion object {
        private const val TAG = "ThermalGuard"

        /** 降级阈值：达到此温度就离开 FULL，停重任务（全速档没有独立上限，靠它当分界） */
        const val THRESHOLD_REDUCED_C = 42

        /** 最低阈值：达到此温度只保留心跳 */
        const val THRESHOLD_MINIMAL_C = 46

        /** 可信的摄氏度范围（含两端）。 */
        private val PLAUSIBLE_TEMP_C = 1..120

        /** 这个温度读数可信吗？ */
        fun isPlausibleTempC(t: Int): Boolean = t in PLAUSIBLE_TEMP_C

        private val THERMAL_ZONE_CANDIDATES = listOf(
            "/sys/class/thermal/thermal_zone0/temp",   
            "/sys/class/thermal/thermal_zone1/temp",
            "/sys/class/thermal/thermal_zone2/temp",
            "/sys/devices/virtual/thermal/thermal_zone0/temp",
        )

        /** sysfs 连续读不到多少轮就放弃轮询（安知是 platform_app，读不到就是读不到，别刷 audit） */
        private const val SYSFS_MISS_LIMIT = 3
    }

    /** 温度等级（只有两个阈值点，划出三段；不要为"全速"再补一个上限常量——它不会参与判定） */
    enum class Level {
        /** < 42°C：全速运行 */
        FULL,
        /** 42–46°C：挂起 CC、记忆库向量检索等重任务，保留心跳 + 纯指令缓存 + 通知过滤 */
        REDUCED,
        /** ≥ 46°C：挂起所有非紧急后台任务，仅保留心跳 + WebSocket 保活 */
        MINIMAL
    }

    // ── 状态 ──

    private val _currentLevel = MutableStateFlow(Level.FULL)
    val currentLevel: StateFlow<Level> = _currentLevel.asStateFlow()

    private val _currentTemp = MutableStateFlow(0)
    val currentTemp: StateFlow<Int> = _currentTemp.asStateFlow()

    @Volatile
    private var running = false

    private var pollJob: Job? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val listeners =
        java.util.concurrent.CopyOnWriteArrayList<(Level) -> Unit>()

    /** 上次从 status_update 收到的温度。 */
    @Volatile
    private var lastStatusUpdateTemp: Int? = null

    // ── 热档位通道实测：sysfs °C 被 SELinux 拒，这条才是 App 域真拿得到的温度信号） ──

    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val mainExecutor: Executor = Executor { command -> mainHandler.post(command) }

    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    @Volatile
    private var sysfsMisses = 0

    /** 热档位变化回调（值是 PowerManager 的 THERMAL_STATUS_* 常量）。 */
    var onThermalStatus: ((Int) -> Unit)? = null

    // ── 公开接口 ──

    /** 启动温度通道：注册 PowerManager 热档位监听 + sysfs °C 轮询（读不到会自动放弃） */
    fun start() {
        if (running) return
        running = true
        startThermalStatusListener()

        val first = readSysfsTemp()
        Log.i(
            TAG,
            if (first == null) "sysfs 温度首读：读不到（本机 platform_app 被 SELinux 拒于 sysfs_thermal 之外）"
            else "sysfs 温度首读：${first}°C"
        )
        if (first != null) {
            _currentTemp.value = first
            evaluateLevel(first)
        } else {
            sysfsMisses = 1
        }

        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive && running && sysfsMisses < SYSFS_MISS_LIMIT) {
                delay(pollIntervalMs)
                val sysTemp = readSysfsTemp()
                if (sysTemp == null) {
                    sysfsMisses++
                    continue
                }
                sysfsMisses = 0
                _currentTemp.value = sysTemp
                evaluateLevel(sysTemp)
            }
            if (isActive && running) {
                Log.w(
                    TAG,
                    "sysfs 温度连续 $sysfsMisses 轮读不到，停止轮询（再轮下去只是每 30 秒往内核 audit 灌 4 条 denial）" +
                        "—— 过热信号只剩 PowerManager 热档位"
                )
            }
        }
        Log.i(TAG, "温度阀门已启动 (poll=${pollIntervalMs}ms)")
    }

    /** 注册热档位监听。 */
    private fun startThermalStatusListener() {
        val pm = powerManager ?: run {
            Log.w(TAG, "拿不到 PowerManager，热档位通道不可用")
            return
        }
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            Log.i(TAG, "热档位变化: $status（≥${PowerManager.THERMAL_STATUS_SEVERE} 算过热；这是档位不是摄氏度）")

            try {
                onThermalStatus?.invoke(status)
            } catch (e: Exception) {
                Log.w(TAG, "热档位回调失败（非致命）: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        thermalListener = listener
        try {
            pm.addThermalStatusListener(mainExecutor, listener)
            Log.i(TAG, "热档位监听已注册，当前档位: ${pm.currentThermalStatus}")
        } catch (e: Exception) {
            Log.w(TAG, "热档位监听注册失败，过热唤醒只剩 sysfs 一条路: ${e.message}")
            thermalListener = null
        }
    }

    fun stop() {
        running = false
        pollJob?.cancel()
        pollJob = null

        sysfsMisses = 0
        thermalListener?.let { l ->
            try {
                powerManager?.removeThermalStatusListener(l)
            } catch (e: Exception) {
                Log.w(TAG, "热档位监听注销异常: ${e.message}")
            }
        }
        thermalListener = null
        Log.i(TAG, "温度阀门已停止")
    }

    /** 从 status_update 更新当前温度。 */
    fun updateTemp(cpuTemp: Int) {

        if (!isPlausibleTempC(cpuTemp)) {
            Log.w(TAG, "忽略不可信的温度读数 cpu_temp=$cpuTemp（合理范围 " +
                "${PLAUSIBLE_TEMP_C.first}..${PLAUSIBLE_TEMP_C.last}°C，" +
                "毫摄氏度或 0 都算不可信），保持当前档位 ${_currentLevel.value}")
            return
        }
        lastStatusUpdateTemp = cpuTemp
        _currentTemp.value = cpuTemp
        evaluateLevel(cpuTemp)
    }

    fun onLevelChange(listener: (Level) -> Unit) {
        listeners.add(listener)
    }

    fun removeLevelListener(listener: (Level) -> Unit) {
        listeners.remove(listener)
    }

    // ── 便捷查询 ──

    /** 当前是否允许 CC（双模型 code creation agent loop） */
    fun canRunCC(): Boolean = _currentLevel.value == Level.FULL

    fun canRunMemorySearch(): Boolean = _currentLevel.value == Level.FULL

    fun canRunCDP(): Boolean = _currentLevel.value != Level.MINIMAL

    fun canRunHeavyTask(): Boolean = _currentLevel.value == Level.FULL

    // ── 内部 ──

    private fun evaluateLevel(cpuTemp: Int) {
        val newLevel = when {
            cpuTemp >= THRESHOLD_MINIMAL_C -> Level.MINIMAL
            cpuTemp >= THRESHOLD_REDUCED_C -> Level.REDUCED
            else -> Level.FULL
        }

        val oldLevel = _currentLevel.value
        if (newLevel != oldLevel) {
            Log.w(TAG, "温度阀门切换: $oldLevel → $newLevel (cpu_temp=${cpuTemp}°C)")
            _currentLevel.value = newLevel

            mainHandler.post {
                for (listener in listeners) {
                    try {
                        listener(newLevel)
                    } catch (e: Exception) {
                        Log.w(TAG, "温度监听器异常: ${e.message}")
                    }
                }
            }
        }
    }

    /** 从 sysfs 读取 CPU 温度（毫摄氏度 → 摄氏度）。 */
    private fun readSysfsTemp(): Int? {
        for (path in THERMAL_ZONE_CANDIDATES) {
            try {
                val file = File(path)
                if (!file.exists() || !file.canRead()) continue
                val raw = file.readText().trim()
                val milliC = raw.toIntOrNull() ?: continue
                val celsius = milliC / 1000
                if (isPlausibleTempC(celsius)) return celsius
            } catch (_: Exception) { continue }
        }
        return null
    }
}
