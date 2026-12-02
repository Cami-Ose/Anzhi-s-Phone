package com.anzhi.os.hardware

import android.util.Base64

/**
 * 刚录到的那段音频的暂存处。
 *
 * `listen` 是工具调用，工具结果只能是文字 —— 音频送不到模型眼前。
 * 所以录完先放这儿，下一轮 `postProxyChat` 把它挂成一条带 `audio` 的 user 消息，
 * 网关 `llm_wire.py` 认这个字段（OpenAI 走 `input_audio`、Gemini 走 `inlineData`）。
 *
 * **取一次就清空**：同一段音频在历史里重复发，每轮都要多付一次钱，
 * 而且她会以为自己又听了一遍。
 */
object AnzhiPendingAudio {

    @Volatile
    private var dataUrl: String? = null

    /** 本次录了几秒（拼那句话用）。 */
    @Volatile
    private var seconds: Int = 0

    fun put(wav: ByteArray, seconds: Int) {
        if (wav.isEmpty()) return
        val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
        dataUrl = "data:audio/wav;base64,$b64"
        this.seconds = seconds
    }

    /** 取走这一段（取完就没了）。没有就返回 null。 */
    fun take(): Pair<String, Int>? {
        val d = dataUrl ?: return null
        val s = seconds
        dataUrl = null
        seconds = 0
        return d to s
    }

    fun clear() {
        dataUrl = null
        seconds = 0
    }
}
