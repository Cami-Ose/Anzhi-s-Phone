package com.anzhi.os.hardware

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.PowerManager
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * 麦克风：**她自己听一次，不是常开**（PLAN 第四节）。
 *
 * 三条底线，写死在代码里而不是靠调用方自觉：
 *
 * 1. **上限 30 秒** —— 她可以要求 10 秒 / 30 秒，但不能要「一直听」
 * 2. **屏幕亮着就不录** —— 你在用手机的时候不该被偷听
 * 3. **每次都记审计** —— 何时、听了几秒。不能悄悄听
 *
 * 录出来直接给音频（PCM→WAV），**不转文字**：模型自己会听，
 * 转写反而丢掉声调、情绪、环境音。
 */
object AnzhiMicProbe {

    private const val TAG = "AnzhiMicProbe"

    /** 硬上限。她要更长的也不给 —— 那不是「听一次」了。 */
    const val MAX_SECONDS = 30
    const val DEFAULT_SECONDS = 10

    private const val SAMPLE_RATE = 16_000

    /** 录音结果：WAV 字节 + 实际秒数（审计要记真实值，不是她要的值）。 */
    data class Clip(val wav: ByteArray, val seconds: Int) {
        val bytes: Int get() = wav.size
    }

    /**
     * 录一段。
     *
     * @param seconds 她要几秒，会被夹到 1..30
     * @return null = 没录成。**每一种失败都有自己的日志**，不静默返回 null
     */
    fun listen(context: Context, seconds: Int = DEFAULT_SECONDS): Clip? {
        val want = seconds.coerceIn(1, MAX_SECONDS)

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "没有 RECORD_AUDIO，不录")
            return null
        }

        if (isScreenOn(context)) {
            Log.i(TAG, "屏幕亮着，不在人用手机的时候偷听")
            return null
        }

        var record: AudioRecord? = null
        return try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                Log.w(TAG, "最小缓冲算不出来（$minBuf）")
                return null
            }

            record = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, SAMPLE_RATE * 2 * want))
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord 没初始化起来（state=${record.state}）")
                return null
            }

            val pcm = ByteArrayOutputStream()
            val chunk = ShortArray(SAMPLE_RATE / 10)
            val chunkBytes = ByteArray(chunk.size * 2)

            record.startRecording()
            val startedAt = android.os.SystemClock.elapsedRealtime()
            val deadline = startedAt + want * 1000L

            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                val n = record.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_INVALID_OPERATION || n == AudioRecord.ERROR_BAD_VALUE) {
                        Log.w(TAG, "读麦克风出错（$n），停")
                        break
                    }
                    continue
                }
                // 小端写回 PCM
                for (i in 0 until n) {
                    val s = chunk[i].toInt()
                    chunkBytes[i * 2] = (s and 0xFF).toByte()
                    chunkBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                }
                pcm.write(chunkBytes, 0, n * 2)
            }

            val elapsedMs = android.os.SystemClock.elapsedRealtime() - startedAt
            val data = pcm.toByteArray()

            // 一秒都没录到就是没录成 —— 别把空音频当「听过了」递上去
            if (data.size < SAMPLE_RATE) {
                Log.w(TAG, "录到的太短（${data.size} 字节），当没录成")
                return null
            }

            val realSeconds = (elapsedMs / 1000).toInt().coerceIn(1, MAX_SECONDS)
            Log.i(TAG, "录了 ${realSeconds}s（${data.size} 字节，源=MIC）")
            Clip(wavOf(data), realSeconds)
        } catch (e: SecurityException) {
            Log.w(TAG, "录音权限被拒: ${e.message}")
            null
        } catch (e: Exception) {
            Log.w(TAG, "录音失败: ${e.javaClass.simpleName} ${e.message}")
            null
        } finally {
            try {
                record?.stop()
            } catch (_: Exception) {
            }
            try {
                record?.release()
            } catch (_: Exception) {
            }
        }
    }

    /** 包一层 44 字节 WAV 头 —— 网关的 `_wav_info` 从头解析真实采样率。 */
    private fun wavOf(pcm: ByteArray): ByteArray {
        val total = pcm.size + 44
        val out = ByteArrayOutputStream(total)
        fun le32(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF)
            out.write((v shr 24) and 0xFF)
        }
        fun le16(v: Int) {
            out.write(v and 0xFF)
            out.write((v shr 8) and 0xFF)
        }
        out.write("RIFF".toByteArray())
        le32(total - 8)
        out.write("WAVE".toByteArray())
        out.write("fmt ".toByteArray())
        le32(16)
        le16(1)                    // PCM
        le16(1)                    // 单声道
        le32(SAMPLE_RATE)
        le32(SAMPLE_RATE * 2)      // 字节率
        le16(2)                    // 块对齐
        le16(16)                   // 位深
        out.write("data".toByteArray())
        le32(pcm.size)
        out.write(pcm)
        return out.toByteArray()
    }

    private fun isScreenOn(context: Context): Boolean = try {
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
    } catch (e: Exception) {
        // 判不了就当亮着 —— **宁可少听，不可多听**
        true
    }
}
