package com.anzhi.os

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** 全局动作事务锁 —— 防幽灵按键。 */
object ActionTransactionLock {
    private const val TAG = "ActionTransactionLock"

    /** 单个动作的执行上限；超了按"被打断"处理，不是"正常结束" */
    private const val ACTION_TIMEOUT_MS = 120_000L

    // ── 状态枚举 ──

    enum class State {
        /** 空闲——无任务在执行，队列为空 */
        IDLE,
        /** 忙碌——正在执行任务，新请求进 FIFO 队列 */
        BUSY
    }

    enum class CancelReason {
        /** 被新任务打断（Cami 发了新指令） */
        PREEMPTED,
        /** 超时（单任务执行超 120 秒） */
        TIMEOUT,
        /** 执行异常 */
        ERROR,
        /** 主动取消 */
        MANUAL
    }

    // ── 数据类 ──

    /** 一个动作事务。 */
    data class ActionTask(
        val id: String = UUID.randomUUID().toString(),
        val canCancelPrevious: Boolean = true,
        val description: String = "",
        val createdAt: Long = System.currentTimeMillis(),
        val action: (suspend () -> Unit)? = null,
        /** 任务被丢弃（一步没跑）时回调，参数是丢它的原因。 */
        val onDiscarded: ((DiscardReason) -> Unit)? = null
    )

    /** 任务为什么一步都没跑。 */
    enum class DiscardReason {
        /** 队列已经关了（服务在停）—— 不是 Cami 的意思，重启后重发就行。 */
        QUEUE_CLOSED,
        /** 被后来的指令挤掉了（新一轮 DS 请求把排队的这批顶掉）。 */
        PREEMPTED,
        /** 紧急停止。 */
        EMERGENCY_STOP,
        /** 任务本身没有 action（调用方传错了）。 */
        EMPTY_ACTION
    }

    /** 锁状态变更事件。 */
    data class StateChangeEvent(
        val from: State,
        val to: State,
        val activeTaskId: String?,
        val activeTaskDesc: String?,
        val timestamp: Long = System.currentTimeMillis()
    )

    // ── 内部状态 ──

    private val _state = AtomicReference(State.IDLE)
    val currentState: State get() = _state.get()

    private val _activeTaskId = AtomicReference<String?>(null)
    val activeTaskId: String? get() = _activeTaskId.get()

    private val _activeTaskDesc = AtomicReference<String?>(null)
    val activeTaskDesc: String? get() = _activeTaskDesc.get()

    /** 当前任务的 Job 引用（用于 cancel）。 */
    @Volatile
    private var currentJob: Job? = null

    /** 最近一次取消的原因（`null` = 没被取消过）。 */
    @Volatile
    var lastCancelReason: CancelReason? = null
        private set

    /** 取出并清掉取消原因（一次性消费：读到一次就归零，免得下一轮误读成自己也超时）。 */
    fun consumeCancelReason(): CancelReason? {
        val r = lastCancelReason
        lastCancelReason = null
        return r
    }

    private val queue = Channel<ActionTask>(Channel.UNLIMITED)

    private val pendingCounter = AtomicInteger(0)

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    /** 处理器是否已启动（确保 processQueue 只启动一次） */
    @Volatile
    private var processorStarted = false

    /** 紧急停止旗：立起来之后 `processQueue` 取到的任务一律丢弃。 */
    @Volatile
    private var emergencyStopRequested = false

    /** 处理器退出时复位。 */
    @Synchronized
    private fun resetProcessor() {
        processorStarted = false
    }

    /** 状态变更监听器（写时复制：add/remove 在任意线程，notify 在 IO 线程遍历） */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(StateChangeEvent) -> Unit>()

    // ── 公开接口 ──

    fun isIdle(): Boolean = _state.get() == State.IDLE

    fun isBusy(): Boolean = _state.get() == State.BUSY

    /** 提交一个动作事务。 */
    fun submit(task: ActionTask) {
        Log.d(TAG, "提交任务: ${task.id.take(8)}... \"${task.description}\"" +
                " (可打断=${task.canCancelPrevious})")

        if (isBusy() && task.canCancelPrevious) {
            Log.i(TAG, "打断当前任务: ${_activeTaskDesc.get()} → 新任务: ${task.description}")
            cancelCurrent(CancelReason.PREEMPTED)
        } else if (!isBusy() && currentJob == null) {

            lastCancelReason = null
        }

        val sent = queue.trySend(task)
        if (sent.isFailure) {
            Log.e(TAG, "任务入队失败（队列已关闭），丢弃: ${task.id.take(8)}... \"${task.description}\"")
            try {
                task.onDiscarded?.invoke(DiscardReason.QUEUE_CLOSED)
            } catch (e: Exception) {
                Log.w(TAG, "丢弃回调抛了: ${e.javaClass.simpleName} ${e.message}")
            }
            return
        }
        pendingCounter.incrementAndGet()

        emergencyStopRequested = false

        startProcessor()
    }

    /** 强行取消当前正在执行的任务。 */
    fun cancelCurrent(reason: CancelReason = CancelReason.MANUAL) {
        val taskId = _activeTaskId.get() ?: return
        val taskDesc = _activeTaskDesc.get()

        Log.w(TAG, "取消任务: ${taskId.take(8)}... \"$taskDesc\" 原因=$reason")
        lastCancelReason = reason

        currentJob?.cancel()
    }

    /** 注册状态变更监听器。 */
    fun addStateListener(listener: (StateChangeEvent) -> Unit) {
        listeners.add(listener)
    }

    /** 移除监听器 —— 与 [addStateListener] 一样，零调用方 */
    fun removeStateListener(listener: (StateChangeEvent) -> Unit) {
        listeners.remove(listener)
    }

    /** 获取当前队列中待执行的任务数（含正在执行的）—— 零外部读取方 */
    fun pendingCount(): Int = pendingCounter.get()

    /** 清空队列 + 取消当前任务。 */
    fun emergencyStop(reason: String = "紧急停止") {
        Log.w(TAG, "⚠️ 紧急停止: $reason")

        emergencyStopRequested = true

        cancelCurrent(CancelReason.MANUAL)

        var drained = 0
        while (true) {
            val task = queue.tryReceive()
            if (task.isSuccess) {
                val t = task.getOrNull()
                Log.d(TAG, "丢弃排队任务: ${t?.description}")

                try {
                    t?.onDiscarded?.invoke(DiscardReason.PREEMPTED)
                } catch (e: Exception) {
                    Log.w(TAG, "丢弃回调抛了: ${e.javaClass.simpleName} ${e.message}")
                }
                drained++
            } else break
        }

        pendingCounter.addAndGet(-drained)
        setBusy(null, null)
    }

    // ── 内部实现 ──

    /** 确保 processor 已启动（幂等） */
    @Synchronized
    private fun startProcessor() {
        if (processorStarted) return
        processorStarted = true
        scope.launch { processQueue() }
        Log.d(TAG, "队列处理器已启动")
    }

    /** 队列处理循环。 */
    private suspend fun processQueue() {
        try {
            for (task in queue) {

                if (emergencyStopRequested) {
                    Log.w(TAG, "紧急停止中，丢弃任务: ${task.id.take(8)}... \"${task.description}\"")
                    pendingCounter.decrementAndGet()

                    try {
                        task.onDiscarded?.invoke(DiscardReason.EMERGENCY_STOP)
                    } catch (e: Exception) {
                        Log.w(TAG, "丢弃回调抛了: ${e.javaClass.simpleName} ${e.message}")
                    }
                    continue
                }
                val prevState = _state.get()

                Log.d(TAG, "开始执行: ${task.id.take(8)}... \"${task.description}\"")
                setBusy(task.id, task.description)

                notifyListeners(StateChangeEvent(
                    from = prevState,
                    to = State.BUSY,
                    activeTaskId = task.id,
                    activeTaskDesc = task.description
                ))

                try {
                    if (task.action == null) {
                        Log.w(TAG, "任务 action 为空: ${task.description}")

                        try {
                            task.onDiscarded?.invoke(DiscardReason.EMPTY_ACTION)
                        } catch (e: Exception) {
                            Log.w(TAG, "丢弃回调抛了: ${e.javaClass.simpleName} ${e.message}")
                        }
                        continue
                    }

                    val job = scope.async {
                        task.action.invoke()
                    }
                    currentJob = job

                    withTimeout(ACTION_TIMEOUT_MS) {
                        job.await()
                    }
                } catch (e: TimeoutCancellationException) {

                    Log.e(TAG, "任务超时: ${task.description}")

                    lastCancelReason = CancelReason.TIMEOUT
                    currentJob?.cancel()
                } catch (e: CancellationException) {
                    Log.i(TAG, "任务被取消: ${task.description}")

                } catch (e: Exception) {
                    Log.e(TAG, "任务异常: ${task.description} — ${e.message}")
                } finally {
                    currentJob = null

                    pendingCounter.decrementAndGet()
                    setBusy(null, null)
                    notifyListeners(StateChangeEvent(
                        from = State.BUSY,
                        to = State.IDLE,
                        activeTaskId = null,
                        activeTaskDesc = null
                    ))
                }
            }

            Log.w(TAG, "队列 Channel 已关闭，处理器退出")
        } finally {

            resetProcessor()
        }
    }

    private fun setBusy(taskId: String?, taskDesc: String?) {
        _activeTaskId.set(taskId)
        _activeTaskDesc.set(taskDesc)
        _state.set(if (taskId != null) State.BUSY else State.IDLE)
    }

    /** 广播状态变更。 */
    private fun notifyListeners(event: StateChangeEvent) {
        for (listener in listeners) {
            try {
                listener(event)
            } catch (e: Exception) {
                Log.w(TAG, "状态监听器异常: ${e.message}")
            }
        }
    }
}
