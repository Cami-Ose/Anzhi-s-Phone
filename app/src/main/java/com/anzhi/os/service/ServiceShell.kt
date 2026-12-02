package com.anzhi.os.service

/* ---- shell 通道：exec / 管道 / 异步读流（自 AnzhiManagerService） ---- */

import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

private const val TAG = "AnzhiManagerService"

/** 一条命令最多等多久（秒）。 */
internal const val SHELL_TIMEOUT_SEC = 10L

/** `destroyForcibly` 之后等子进程真的死掉的上限（秒）。 */
internal const val KILL_GRACE_SEC = 2L

/**
 * 读 stdout / stderr 的线程池。
 *
 * 必须和判超时的那条线分开：`readText` 会一直阻塞到流关闭，孙进程握着管道时
 * 主流会跟着一起卡死，超时判据就永远走不到。
 */
private val STREAM_POOL: ExecutorService = Executors.newCachedThreadPool { r ->
    Thread(r, "anzhi-shell-io").apply { isDaemon = true }
}

private val INPUT_TEXT_RE = Regex("""input\s+text\s+(.+)$""")

/** `input text` 的正文换成字符数（命令会进 logcat）。别的命令原样返回。 */
internal fun redactShellText(command: String): String {
    val m = INPUT_TEXT_RE.find(command) ?: return command
    // 取到行尾为止：引号里有转义（'\\''），按引号配对截会把尾巴留在日志里
    val raw = m.groupValues[1]
    return command.replaceRange(m.range, "input text '••••（${raw.length} 字符）'")
}

/** 跑一条 shell 命令。返回 (退出码, stdout+stderr)；超时或异常时退出码为 -1。 */
internal fun exec(command: String): Pair<Int, String> {
    Log.d(TAG, "shell: ${redactShellText(command)}")
    var process: Process? = null
    return try {
        val p = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
        process = p

        val stdout = readStreamAsync(p.inputStream)
        val stderr = readStreamAsync(p.errorStream)
        val finished = p.waitFor(SHELL_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) {
            try { p.destroyForcibly() } catch (_: Exception) {}
            try { p.waitFor(KILL_GRACE_SEC, TimeUnit.SECONDS) } catch (_: Exception) {}

            try { stdout.cancel(true) } catch (_: Exception) {}
            try { stderr.cancel(true) } catch (_: Exception) {}
            closePipes(p)
            Log.e(TAG, "命令超时: $command")
            -1 to "超时未退出"
        } else {
            val exitCode = p.exitValue()
            val out = awaitStream(stdout) + awaitStream(stderr)
            closePipes(p)
            exitCode to out
        }
    } catch (e: Exception) {
        process?.let { p ->
            try { p.destroyForcibly() } catch (_: Exception) {}
            closePipes(p)
        }
        Log.e(TAG, "命令执行失败: ${e.message}")
        -1 to (e.message ?: "exec 异常")
    }
}

private fun closePipes(p: Process) {
    try { p.inputStream.close() } catch (_: Exception) {}
    try { p.errorStream.close() } catch (_: Exception) {}
    try { p.outputStream.close() } catch (_: Exception) {}
}

/** 后台线程读完一个流（`readText` 阻塞到流关闭，不能放在判超时的那条线上）。 */
private fun readStreamAsync(s: java.io.InputStream): Future<String> =
    STREAM_POOL.submit<String> {
        try {
            s.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            ""
        }
    }

/** 取读流结果，**最多等 KILL_GRACE_SEC**。 */
private fun awaitStream(future: Future<String>): String = try {
    future.get(KILL_GRACE_SEC, TimeUnit.SECONDS)
} catch (e: Exception) {
    try { future.cancel(true) } catch (_: Exception) {}
    Log.w(TAG, "读流超过 ${KILL_GRACE_SEC}s 没收完（有孙进程握着管道？），放弃这一半输出")
    ""
}
