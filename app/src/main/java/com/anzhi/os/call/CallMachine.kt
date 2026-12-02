package com.anzhi.os.call

/**
 * 通话状态机的**纯逻辑**部分（PLAN 第四节：把 `/box/call/call.js` 逐段搬成 Kotlin）。
 *
 * 这里一行 IO 都没有 —— 不收音频、不发请求、不放声音。
 * 收什么、发什么、放什么由外面那层喂进来、拿出去。
 * 这么切是为了两件事：这段能用测试逐条量；IO 层换掉的时候逻辑不用动。
 *
 * 基准是 VPS 上 `call.js`（1177 行，2026-11-21 抄的数值）。
 * 数值一个都不许"顺手调调"—— 那些是她在真机上试出来的。
 */
class CallMachine {

    companion object {
        // ── 音频门限（call.js:51-73） ──
        /** 噪声底的上限。话再响也就这么高 —— 否则噪声一大就永远判不出说话。 */
        const val RMS_THRESHOLD = 0.02
        /** 噪声底的下限。全静音时别让门限掉到 0，那样一点杂音就算开口。 */
        const val RMS_FLOOR = 0.014
        /** 噪声底平滑：新样本只占 5%。 */
        const val NOISE_ALPHA = 0.05
        /** 门限 = 噪声底 × 3.5，夹在 [FLOOR, THRESHOLD] 之间。 */
        const val NOISE_GAIN = 3.5
        /** 静音多久算一句说完。 */
        const val SILENCE_MS = 400
        /** 连续出声多久算"她可能要插话"（抢话候选）。 */
        const val CANDIDATE_MS = 40
        /** 候选挂多久没下文就撤销。 */
        const val CANDIDATE_TTL_MS = 6000L
        /** 一句话不到半秒，丢掉（多半是咳嗽/关门）。 */
        const val MIN_SEGMENT_MS = 500

        // ── 沉默看护（call.js:84-85） ──
        /** 安静这么久，先让她自己决定说不说。 */
        const val SILENCE_FIRST_S = 12
        const val SILENCE_MIN_S = 10
        const val SILENCE_MAX_S = 300

        // ── 抢话三级（call.js:391-393） ──
        /** 应声：她只是"嗯"了一声，那是在听，别停。 */
        val BACKCHANNEL = setOf("嗯", "啊", "哼", "对", "好", "嗯嗯")
        /** 指令：真要打断。 */
        val STOP_WORDS = setOf("停", "停下", "等等", "等一下", "别", "别说", "不是")
        /** 指令前缀：以这些开头的也算打断（"不是这样"、"别说了"）。 */
        val STOP_PREFIX = listOf("停下", "等等", "等一下", "别说", "不是")

        /** 切句边界。`…` 也在里面 —— 她说话常带省略号，那里可以换气。 */
        val BOUNDARY = setOf('。', '！', '？', '…', '\n')

        /** 整通固定一只耳朵：第一句随机选一边，之后不再变。 */
        fun pickCallPosition(random: java.util.Random): String =
            "fix:" + if (random.nextBoolean()) "左耳" else "右耳"

        /** `<wait:N>` 必须是**整段**就这一样（call.js:722 的 ^…$）。 */
        private val WAIT_RE = Regex("^\\s*<wait\\s*[:：]\\s*(\\d+)\\s*>\\s*$")
    }

    // ── 音频状态 ──
    /** 现在这门限是多少（随噪声底浮动）。 */
    var noiseFloor: Double = 0.004
        private set

    private var silentMs = 0
    private var voiceMs = 0
    private var speaking = false
    private var segmentMs = 0

    /** 现在是否在收一句话。 */
    val isSpeaking: Boolean get() = speaking

    /** 这一句已经收了多少毫秒。 */
    val currentSegmentMs: Int get() = segmentMs

    /** 当前门限值。 */
    fun speechThresholdNow(): Double =
        maxOf(RMS_FLOOR, minOf(RMS_THRESHOLD, noiseFloor * NOISE_GAIN))

    /** 一帧音频进来之后，状态机要做什么。 */
    enum class AudioAction {
        /** 什么都不用做。 */
        NONE,
        /** 刚开始出声。 */
        SPEECH_STARTED,
        /** 够长了，她可能想插话 —— 该暂停播放了。 */
        CANDIDATE_SPEECH,
        /** 这句说完了 —— 把缓冲区送去 ASR。 */
        SEGMENT_DONE,
        /** 太短了，丢掉。 */
        SEGMENT_DISCARDED,
    }

    /**
     * 喂一帧。
     *
     * @param rms 这一帧的均方根音量
     * @param bufferMs 这一帧多长（毫秒）
     * @param candidateActive 外面那个抢话候选是不是还挂着
     * @return 这一步该干什么
     */
    fun onAudioFrame(rms: Double, bufferMs: Int, candidateActive: Boolean): AudioAction {
        val th = speechThresholdNow()
        silentMs += bufferMs

        if (rms >= th) {
            if (!speaking) {
                speaking = true
                voiceMs = 0
                segmentMs = 0
            }
            silentMs = 0
            voiceMs += bufferMs
        } else if (rms < th * 0.7) {
            // 明显低于门限才算"没在说"；中间那段灰区不算，免得字被切碎
            voiceMs = 0
        }

        var action = AudioAction.NONE

        if (speaking) {
            segmentMs += bufferMs
            if (!candidateActive && voiceMs >= CANDIDATE_MS) action = AudioAction.CANDIDATE_SPEECH
        } else {
            // 没在说话时才更新噪声底 —— 说话的声音不该拉高门限
            noiseFloor = noiseFloor * (1.0 - NOISE_ALPHA) + rms * NOISE_ALPHA
        }

        if (speaking && silentMs >= SILENCE_MS) {
            val wasTooShort = segmentMs < MIN_SEGMENT_MS
            speaking = false
            silentMs = 0
            voiceMs = 0
            segmentMs = 0
            // 说完这条优先于候选：反正这一句已经结束了
            return if (wasTooShort) AudioAction.SEGMENT_DISCARDED else AudioAction.SEGMENT_DONE
        }

        return action
    }

    /** 外部要强停（挂断/出错）时把音频侧清干净。 */
    fun resetAudio() {
        speaking = false
        silentMs = 0
        voiceMs = 0
        segmentMs = 0
    }

    // ── 抢话判定 ──

    /**
     * 抢话三级（call.js:399-411 / 539-554）。
     *
     * 关键在那个 `overlap`：**只有在安知正说着的时候插进来**才算抢话。
     * 她正常接话（安知已经说完了）不是抢话，别去打断。
     */
    enum class Interruption {
        /** 安知没在说话，她正常开口。 */
        NONE,
        /** 应声（嗯/对/好）—— 她在听，继续播。 */
        BACKCHANNEL,
        /** 真打断（停/等等/别说）—— 停下来。 */
        COMMAND,
        /** 其余插话 —— 也算打断。 */
        OVERLAP,
    }

    fun classifyInterruption(recognized: String, overlapped: Boolean): Interruption {
        if (!overlapped) return Interruption.NONE
        val t = trimToken(recognized)
        if (t.isEmpty()) return Interruption.NONE    // 没听清就当没发生，别乱打断
        if (t in BACKCHANNEL) return Interruption.BACKCHANNEL
        if (t in STOP_WORDS) return Interruption.COMMAND
        if (STOP_PREFIX.any { t.startsWith(it) }) return Interruption.COMMAND
        return Interruption.OVERLAP
    }

    /** 去掉首尾的空白和标点（call.js:395-397）。 */
    fun trimToken(s: String?): String {
        if (s == null) return ""
        return s.trim { it.isWhitespace() || it in TRIM_CHARS }
    }

    private val TRIM_CHARS = setOf('。', '，', '、', '！', '？', '…', ',', '.', '!', '?', '~', '～')

    // ── 流式切句（call.js:681-761） ──

    /**
     * 流式接 delta，凑够一句就吐一句。
     *
     * 这是「边生成边合成边播」的关键：不等整段生成完，凑到一个句号就送去 TTS。
     * 内部记住读到哪儿（`tail`），所以同一个实例要**反复喂**同一个回合的增量。
     */
    class SentenceFeeder {
        private val sb = StringBuilder()
        private var tail = 0
        /** 这一回合挂了位置标记（`≋POS:左耳≋`），下一句用。 */
        var pendingPos: String = ""
            private set
        /** 这一回合是"沉默模式"（她只回了个 wait），整段不念。 */
        var silentRound = false
            private set

        /** 这一回合到目前为止的全部内容（抹掉标记之后）。 */
        val fullText: String get() = sb.toString()

        /** 把一整段换成空（新一轮开始时调）。 */
        fun reset() {
            sb.setLength(0)
            tail = 0
            pendingPos = ""
            silentRound = false
        }

        /**
         * 喂一段增量，返回这次能切出来的句子（可能空）。
         *
         * `≋TONE:…≋` 直接抹掉；`≋POS:…≋` 抹掉并把位置挂到下一句。
         * 这两样是安知自己写的语气/声像标记，不该念出来。
         */
        fun feed(delta: String): List<String> {
            sb.append(delta)
            stripMarkers()

            if (silentRound) {
                tail = sb.length
                return emptyList()
            }

            val out = ArrayList<String>()
            var buf = StringBuilder()
            var i = tail
            while (i < sb.length) {
                val ch = sb[i]
                if (ch in BOUNDARY) {
                    buf.append(ch)
                    // 连续的标点（"……"、"？！"）算一个边界，别切出空句
                    while (i + 1 < sb.length && sb[i + 1] in BOUNDARY) {
                        i++
                        buf.append(sb[i])
                    }
                    val s = buf.toString().trim()
                    if (s.isNotEmpty()) out.add(s)
                    buf = StringBuilder()
                } else {
                    buf.append(ch)
                }
                i++
            }
            tail = sb.length - buf.length
            return out
        }

        /** 回合结束了，把尾巴上没切进去的剩下的吐出来。 */
        fun flushTail(): List<String> {
            if (silentRound) return emptyList()
            val s = sb.substring(tail.coerceAtMost(sb.length)).trim()
            tail = sb.length
            return if (s.isEmpty()) emptyList() else listOf(s)
        }

        /** 抹掉 `≋TONE:…≋` 和 `≋POS:…≋`。 */
        private fun stripMarkers() {
            var s = sb.toString()
            val before = s.length
            s = TONE_RE.replace(s, "")
            s = POS_RE.replace(s) { m ->
                pendingPos = m.groupValues[1].trim()
                ""
            }
            if (s.length != before) {
                sb.setLength(0)
                sb.append(s)
            }
        }

        companion object {
            private val TONE_RE = Regex("≋TONE:[^≋]*≋")
            private val POS_RE = Regex("≋POS:([^≋]*)≋")
        }
    }

    /** 按句切（call.js:748-761）。整段已成型时用这个。 */
    fun splitSentences(text: String): List<String> {
        val out = ArrayList<String>()
        var buf = StringBuilder()
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            buf.append(ch)
            if (ch in BOUNDARY) {
                while (i + 1 < text.length && text[i + 1] in BOUNDARY) {
                    i++
                    buf.append(text[i])
                }
                val s = buf.toString().trim()
                if (s.isNotEmpty()) out.add(s)
                buf = StringBuilder()
            }
            i++
        }
        val s = buf.toString().trim()
        if (s.isNotEmpty()) out.add(s)
        return out
    }

    // ── 沉默看护（call.js:721-746, 1096-1147） ──

    /** 她回了个 `<wait:N>` 的话，N 是多少（夹到 [10, 300]）；不是这种回复就 0。 */
    fun parseWaitReply(reply: String?): Int {
        if (reply == null) return 0
        // 必须**整段**就是一个 <wait:N>，前后带别的内容不算（call.js:722 的 ^...$）
        val m = WAIT_RE.matchEntire(reply) ?: return 0
        val n = m.groupValues[1].toIntOrNull() ?: return 0
        if (n <= 0) return 0
        return n.coerceIn(SILENCE_MIN_S, SILENCE_MAX_S)
    }

    /**
     * 该不该触发"沉默"了。
     *
     * 只有**真安静**才触发：录着、说着、识别着、生成着、播着，任何一样在跑都不算。
     */
    fun shouldFireSilence(
        nowMs: Long,
        dueAtMs: Long,
        recording: Boolean,
        speaking: Boolean,
        candidateActive: Boolean,
        asrBusy: Boolean,
        busy: Boolean,
        ttsPlaying: Boolean,
        ttsQueueSize: Int,
        pausedLine: Boolean,
        micOn: Boolean,
    ): Boolean {
        if (!micOn) return false
        if (recording || speaking || candidateActive || asrBusy) return false
        if (busy || ttsPlaying || ttsQueueSize > 0 || pausedLine) return false
        return dueAtMs > 0 && nowMs >= dueAtMs
    }

    /** 安静了多久（秒），用于写进 `<voice_silence_event>`。 */
    fun quietSeconds(nowMs: Long, quietSinceMs: Long): Int =
        maxOf(1, Math.round((nowMs - quietSinceMs) / 1000.0).toInt())

    /**
     * 沉默事件那段话（call.js:710-719 逐字抄）。
     *
     * 交给安知自己决定：说、还是 `<wait:N>` 再看一眼。
     */
    fun silenceEventText(seconds: Int, hasAssistantSpoken: Boolean): String {
        val lead = if (hasAssistantSpoken) "在上一段语音播放完毕后,已连续"
        else "在通话接通后,已连续"
        return "<voice_silence_event>\n用户 $lead $seconds 秒没有讲话。麦克风开启,连接正常。\n" +
            "请结合刚才的对话,依照你自己的意愿继续等待或自然开口。若你有想谈的话题、或者只是想找她说话,可以主动开口。\n" +
            "现在不想说话的话,只回复一行 <wait:N>(N 是 10~300 之间的整数,表示 N 秒后再看你一眼),不要输出别的内容。\n" +
            "</voice_silence_event>"
    }
}
