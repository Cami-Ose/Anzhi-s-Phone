package com.anzhi.os.action

/** 安知动作定义 —— LLM tool call → 手机操作。 */
sealed class AnzhiAction(val typeName: String, open val thought: String) {

    // ── 基础操作（OpenCyvis 15 种） ──

    data class Tap(
        val x: Int,
        val y: Int,
        override val thought: String = ""
    ) : AnzhiAction("tap", thought)

    data class LongPress(
        val x: Int,
        val y: Int,
        override val thought: String = ""
    ) : AnzhiAction("long_press", thought)

    data class OpenApp(
        val appName: String,
        override val thought: String = ""
    ) : AnzhiAction("open_app", thought)

    /** 直达某个 App 的某个界面（`open_app` 只到首页，这个能到「微信扫一扫」）。 */
    data class OpenTarget(
        val target: String,
        /** 给 scheme 补的路径，如 `dl/scan`。 */
        val path: String = "",
        override val thought: String = ""
    ) : AnzhiAction("open_target", thought)

    /** 打开一个 PWA 页（七个网关页面之一）。 */
    data class OpenPwa(
        val page: String,
        override val thought: String = ""
    ) : AnzhiAction("open_pwa", thought)

    /** 震动 —— 只要她感觉得到、又不需要出声的场合。 */
    data class Vibrate(
        val durationMs: Long = DEFAULT_VIBRATE_MS,
        override val thought: String = ""
    ) : AnzhiAction("vibrate", thought) {
        companion object {
            const val DEFAULT_VIBRATE_MS = 200L
            const val MIN_VIBRATE_MS = 10L
            const val MAX_VIBRATE_MS = 5_000L
        }
    }

    /** 抓当前屏幕的明面内容递上 VPS（不翻私有目录）。 */
    data class CaptureScreen(
        override val thought: String = ""
    ) : AnzhiAction("capture_screen", thought)

    /** 在照片上签一句 —— 那句话是安知自己写的，不接受模板。 */
    data class SignPhoto(
        /** 相册里那张的路径。 */
        val path: String,
        /** 她写的那句话（最多 24 字，空的/纯标点/超长一律不签）。 */
        val comment: String,
        val withSignature: Boolean = true,
        override val thought: String = ""
    ) : AnzhiAction("sign_photo", thought)

    /**
     * 她自己听一次（PLAN 第四节）。**不是常开**，上限 30 秒、屏幕亮着就拒。
     *
     * 结论由她听完之后自己写：`conclusion` 空着就只回录音、不落记忆 ——
     * 她还没说听到什么，这里不替她编。
     */
    data class Listen(
        val seconds: Int = 10,
        /** 她听完的判断（可空 —— 空着就是「听了但还没下结论」）。 */
        val conclusion: String = "",
        override val thought: String = ""
    ) : AnzhiAction("listen", thought)

    
    data class Swipe(
        val direction: String = "up",
        val x1: Int? = null,
        val y1: Int? = null,
        val x2: Int? = null,
        val y2: Int? = null,
        override val thought: String = ""
    ) : AnzhiAction("swipe", thought)

    data class KeyEvent(
        val key: String,
        override val thought: String = ""
    ) : AnzhiAction("key_event", thought)

    data class TypeText(
        val text: String,
        override val thought: String = ""
    ) : AnzhiAction("type_text", thought)

    data class Wait(
        /** 等多久（毫秒）。 */
        val durationMs: Long = DEFAULT_WAIT_MS,
        override val thought: String = ""
    ) : AnzhiAction("wait", thought) {
        companion object {
            const val DEFAULT_WAIT_MS = 2000L
            /** 上限：模型说"等十分钟"会把这一轮工具调用卡死在原地 */
            const val MAX_WAIT_MS = 10_000L

            /** 回执文案，两个执行器共用，避免一处改了另一处没改 */
            fun describeDuration(ms: Long): String {
                val tenths = (ms + 50) / 100          
                return if (tenths % 10 == 0L) "${tenths / 10} 秒"
                else "${tenths / 10}.${tenths % 10} 秒"
            }
        }
    }

    data class Finish(
        override val thought: String = "",
        val suggestedRoutineName: String? = null,
        val suggestedRoutineIcon: String? = null
    ) : AnzhiAction("finish", thought)

    data class Fail(
        val reason: String,
        override val thought: String = ""
    ) : AnzhiAction("fail", thought)

    data class AskUser(
        val question: String,
        override val thought: String = ""
    ) : AnzhiAction("ask_user", thought)

    data class HandoffUser(
        val reason: String,
        override val thought: String = ""
    ) : AnzhiAction("handoff_user", thought)

    data class Note(
        val note: String,
        override val thought: String = ""
    ) : AnzhiAction("note", thought)

    data class Remember(
        val key: String,
        val value: String,
        val category: String = "",
        override val thought: String = ""
    ) : AnzhiAction("remember", thought)

    data class ListApps(
        val keyword: String = "",
        override val thought: String = ""
    ) : AnzhiAction("list_apps", thought)

    data class SaveRoutine(
        val routineName: String,
        val routineIcon: String,
        val routineInstruction: String?,
        val scheduleType: String?,
        val scheduleTime: String?,
        val scheduleRepeat: String?,
        val scheduleInterval: Int?,
        val scheduleLocation: String?,
        val scheduleOnEnter: Boolean?,
        override val thought: String = ""
    ) : AnzhiAction("save_routine", thought)

    // ── 安知专属操作 ──

    /** 安知说话 —— 调用 VPS Gemini 生成语音回复 */
    data class Speak(
        val text: String,
        /** 空串 = 安知没点音色。 */
        val voice: String = "",
        /** ⚠️ 当前只进日志，没有任何 TTS 引擎读它 —— 见 onSpeak 调用链 */
        val emotion: String = "neutral",
        override val thought: String = ""
    ) : AnzhiAction("speak", thought)

    
    data class QueryMemory(
        val query: String,
        val category: String = "",          
        val limit: Int = 10,
        override val thought: String = ""
    ) : AnzhiAction("query_memory", thought)

    
    data class LogMood(
        val score: Int,                     
        val label: String,                  
        val note: String = "",              
        override val thought: String = ""
    ) : AnzhiAction("log_mood", thought)

    /** 拨一通电话 —— **直调 `TelecomManager.placeCall`，不是模拟点击拨号盘**。 */
    data class Call(
        val number: String,
        override val thought: String = ""
    ) : AnzhiAction("call", thought)

    // ── 系统原子能力（`ACTION_*` 直调，不经点击）──

    /** 定闹钟 / 定时器 —— `AlarmClock.ACTION_SET_ALARM` / `ACTION_SET_TIMER`。 */
    data class SetAlarm(
        val hour: Int,
        val minute: Int,
        val label: String = "",
        /** true = 定时器（按 [timerSeconds] 倒计时），false = 闹钟。 */
        val isTimer: Boolean = false,
        val timerSeconds: Int = 0,
        val skipUi: Boolean = false,
        override val thought: String = ""
    ) : AnzhiAction("set_alarm", thought)

    /** 建备忘录 —— `ACTION_CREATE_NOTE`；没人接就退回本机便签。 */
    data class CreateNote(
        val subject: String = "",
        val text: String,
        override val thought: String = ""
    ) : AnzhiAction("create_note", thought)

    /** 发短信 —— `ACTION_SENDTO` + `smsto:`，正文预填，不代按发送。 */
    data class SendSms(
        val to: String,
        val body: String,
        override val thought: String = ""
    ) : AnzhiAction("send_sms", thought)

    /** 写日程 —— `CalendarContract` 插入，带开始时刻与时长。 */
    data class AddEvent(
        val title: String,
        /** epoch 毫秒。 */
        val beginMs: Long,
        val durationMinutes: Int = 60,
        val location: String = "",
        val description: String = "",
        val allDay: Boolean = false,
        override val thought: String = ""
    ) : AnzhiAction("add_event", thought)

    /** 导航 / 看地图 —— `geo:` 或高德 / 百度 scheme。 */
    data class Navigate(
        /** 目的地名或「纬度,经度」。 */
        val destination: String,
        val mode: String = "drive",
        val lat: Double? = null,
        val lon: Double? = null,
        override val thought: String = ""
    ) : AnzhiAction("navigate", thought)

    /** 播放控制 —— `MediaSession` 直发 media key。 */
    data class MediaControl(
        /** play / pause / toggle / next / prev / stop */
        val command: String,
        override val thought: String = ""
    ) : AnzhiAction("media_control", thought)

    /** 手电筒开 / 关。 */
    data class Torch(
        val on: Boolean,
        override val thought: String = ""
    ) : AnzhiAction("torch", thought)

    /** 音量 / 铃声模式。 */
    data class SetVolume(
        /** media / ring / alarm / notification / call */
        val stream: String = "media",
        /** 0–100，`null` = 不改（只调模式）。 */
        val percent: Int? = null,
        /** normal / silent / vibrate；给这个就改铃声模式。 */
        val ringerMode: String = "",
        override val thought: String = ""
    ) : AnzhiAction("set_volume", thought)

    /** 读 / 写剪贴板。 */
    data class Clipboard(
        /** read / write */
        val command: String,
        val text: String = "",
        override val thought: String = ""
    ) : AnzhiAction("clipboard", thought)

    /** 分享一段文字或打开一个链接。 */
    data class ShareOrOpen(
        /** share / open */
        val command: String,
        val text: String = "",
        val url: String = "",
        val title: String = "",
        override val thought: String = ""
    ) : AnzhiAction("share_or_open", thought)

    /** 查联系人 —— 只知道名字、不知道号码时先用这个。 */
    data class FindContact(
        val query: String,
        override val thought: String = ""
    ) : AnzhiAction("find_contact", thought)

    /** 屏幕亮度。 */
    data class SetBrightness(
        /** 0–100 */
        val percent: Int,
        override val thought: String = ""
    ) : AnzhiAction("set_brightness", thought)

    /** 查电量 / 充电状态。 */
    data class DeviceStatus(
        /** battery / network / all */
        val what: String = "all",
        override val thought: String = ""
    ) : AnzhiAction("device_status", thought)

    /** 查信息板 —— 取件码、验证码那些从通知里抓出来的东西。 */
    data class ReadInfoBoard(
        /** 只留这一种（code/pickup/…）；空 = 全部 */
        val kind: String = "",
        override val thought: String = ""
    ) : AnzhiAction("read_info_board", thought)

    /** 查当前在哪。 */
    data class WhereAmI(
        override val thought: String = ""
    ) : AnzhiAction("where_am_i", thought)

    /** 查最近的通知。 */
    data class RecentNotifications(
        val limit: Int = 10,
        override val thought: String = ""
    ) : AnzhiAction("recent_notifications", thought)

    /** 查已装应用的详情（包名、版本）。 */
    data class AppInfo(
        val query: String,
        override val thought: String = ""
    ) : AnzhiAction("app_info", thought)

    /** 打开某个应用的系统设置页（清缓存、改权限这类排障常用）。 */
    data class OpenAppSettings(
        val packageName: String,
        override val thought: String = ""
    ) : AnzhiAction("open_app_settings", thought)

    /**
     * 自己按一次快门。
     *
     * **不弹预览**：直接从相机取一张 JPEG 落盘。她要的是图，不是让人按快门。
     * 拍成之后要不要签名、要不要进相册，由下一步的动作决定。
     */
    data class TakePhoto(
        /** `back` / `front`。 */
        val lens: String = "back",
        override val thought: String = ""
    ) : AnzhiAction("take_photo", thought)

    /** 看相册：列最近的照片，或按名字找一张。 */
    data class LookGallery(
        /** 要找的词（文件名/相册名）；空 = 列最近的。 */
        val query: String = "",
        val limit: Int = 20,
        override val thought: String = ""
    ) : AnzhiAction("look_gallery", thought)

    /** 今天走了多少步 / 这台手机能感觉到哪些身体相关的东西。 */
    data class BodyRead(
        /** `steps` / `capabilities` / `proximity` / `all` */
        val what: String = "all",
        override val thought: String = ""
    ) : AnzhiAction("body_read", thought)

    /** 轨迹：走过的地方（本机库里的点）。 */
    data class LookTrack(
        /** 最多多少个点。 */
        val limit: Int = 200,
        override val thought: String = ""
    ) : AnzhiAction("look_track", thought)

    // ── 工厂方法 ──

    companion object {
        private fun extractInt(value: Any?): Int? = when (value) {

            is Number -> {
                val d = value.toDouble()
                if (d.isNaN() || d > Int.MAX_VALUE || d < Int.MIN_VALUE) null else value.toInt()
            }

            is String -> value.trim().toIntOrNull()
                ?: value.trim().toDoubleOrNull()?.let { d ->

                    if (d.isNaN() || d > Int.MAX_VALUE || d < Int.MIN_VALUE) null else d.toInt()
                }   
            is List<*> -> when (val first = value.firstOrNull()) {
                is Number -> {
                    val d = first.toDouble()
                    if (d.isNaN() || d > Int.MAX_VALUE || d < Int.MIN_VALUE) null else first.toInt()
                }
                is String -> first.trim().toIntOrNull()
                    ?: first.trim().toDoubleOrNull()?.let { d ->
                        if (d.isNaN() || d > Int.MAX_VALUE || d < Int.MIN_VALUE) null else d.toInt()
                    }
                else -> null
            }
            else -> null
        }

        /** 时间戳要 long（epoch 毫秒），走 Int 会砍掉 2001 年以后的值。 */
        private fun extractLong(value: Any?): Long? = when (value) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull()
                ?: value.trim().toDoubleOrNull()?.toLong()
            is List<*> -> value.firstOrNull()?.let { extractLong(it) }
            else -> null
        }

        private fun extractDouble(value: Any?): Double? = when (value) {
            is Number -> value.toDouble().takeIf { !it.isNaN() }
            is String -> value.trim().toDoubleOrNull()
            is List<*> -> value.firstOrNull()?.let { extractDouble(it) }
            else -> null
        }

        /** `org.json` 有时候给的是字符串 `"true"`，直接 `== true` 会漏。 */
        private fun extractBool(value: Any?): Boolean = when (value) {
            is Boolean -> value
            is String -> value.trim().equals("true", ignoreCase = true)
            is Number -> value.toInt() != 0
            is List<*> -> value.firstOrNull()?.let { extractBool(it) } ?: false
            else -> false
        }

        /** 归一化坐标必须落在 0–1000。 */
        private fun checkRange(name: String, v: Int?): Int? {
            if (v == null) return null
            if (v < 0 || v > 1000) {
                throw IllegalArgumentException(
                    "$name=$v 超出 0–1000 归一化范围（norm 是比例，不是像素）"
                )
            }
            return v
        }

        /** 取必填的 text；空串同样算缺 —— 空输入会被当成"输入成功" */
        private fun requireText(map: Map<String, Any?>, actionType: String): String =
            (map["text"] as? String)?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("$actionType 缺少 text（不能为空）")

        private fun extractCoords(map: Map<String, Any?>): Pair<Int?, Int?> {
            val xVal = map["x"]
            val yVal = map["y"]
            if (xVal is List<*> && xVal.size >= 2 && yVal == null) {

                return Pair(
                    checkRange("x", extractInt(xVal[0])),
                    checkRange("y", extractInt(xVal[1]))
                )
            }

            if (xVal is List<*> || yVal is List<*>) {
                throw IllegalArgumentException(
                    "坐标形状不对：x=$xVal y=$yVal —— tap/long_press 要 {x:数字, y:数字}" +
                        "（或 {x:[x,y]}）；要滑请用 swipe"
                )
            }
            return Pair(checkRange("x", extractInt(xVal)), checkRange("y", extractInt(yVal)))
        }

        /** 从地图里取一组滑动坐标（`x1,y1,x2,y2`）。 */
        private fun extractSwipeCoords(map: Map<String, Any?>): IntArray? {

            fun build(
                n1: String, v1: Any?, n2: String, v2: Any?,
                n3: String, v3: Any?, n4: String, v4: Any?
            ): IntArray {
                val a = checkRange(n1, extractInt(v1))
                    ?: throw IllegalArgumentException("swipe 的 $n1 不是数字/缺失（收到了 ${v1?.let { it::class.simpleName }}）")
                val b = checkRange(n2, extractInt(v2))
                    ?: throw IllegalArgumentException("swipe 的 $n2 不是数字/缺失（收到了 ${v2?.let { it::class.simpleName }}）")
                val c = checkRange(n3, extractInt(v3))
                    ?: throw IllegalArgumentException("swipe 的 $n3 不是数字/缺失（收到了 ${v3?.let { it::class.simpleName }}）")
                val d = checkRange(n4, extractInt(v4))
                    ?: throw IllegalArgumentException("swipe 的 $n4 不是数字/缺失（收到了 ${v4?.let { it::class.simpleName }}）")
                return intArrayOf(a, b, c, d)
            }


            if (map["x1"] != null || map["y1"] != null ||
                map["x2"] != null || map["y2"] != null
            ) {
                return build("x1", map["x1"], "y1", map["y1"],
                             "x2", map["x2"], "y2", map["y2"])
            }


            val xv = map["x"]
            val yv = map["y"]
            if (xv is List<*> && yv is List<*>) {
                if (xv.size < 2 || yv.size < 2) {
                    throw IllegalArgumentException(
                        "swipe 的 x/y 数组各要 2 个数（收到 x=$xv, y=$yv）"
                    )
                }

                return build("x[0]", xv[0], "y[0]", yv[0],
                             "x[1]", xv[1], "y[1]", yv[1])
            }


            val startPair = (map["start"] ?: map["from"]) as? List<*>
            val endPair = (map["end"] ?: map["to"]) as? List<*>
            if (startPair != null || endPair != null) {
                if (startPair == null || endPair == null) {
                    throw IllegalArgumentException(
                        "swipe 的 start/end 要给一对（收到 start=$startPair, end=$endPair）"
                    )
                }
                if (startPair.size < 2 || endPair.size < 2) {
                    throw IllegalArgumentException(
                        "swipe 的 start/end 各要 [x,y] 两个数（收到 start=$startPair, end=$endPair）"
                    )
                }
                return build("start[0]", startPair[0], "start[1]", startPair[1],
                             "end[0]", endPair[0], "end[1]", endPair[1])
            }
            return null
        }

        /** 从 LLM tool call 的 JSON 参数中解析 AnzhiAction。 */
        fun fromMap(map: Map<String, Any?>): AnzhiAction {
            val thought = (map["thought"] as? String) ?: ""
            val actionType = ((map["action_type"] as? String) ?: "fail").trim()

            return when (actionType) {
                "tap" -> extractCoords(map).let { (cx, cy) ->
                    Tap(x = cx ?: throw IllegalArgumentException("tap 缺少 x"),
                        y = cy ?: throw IllegalArgumentException("tap 缺少 y"), thought = thought)
                }
                "long_press" -> extractCoords(map).let { (cx, cy) ->
                    LongPress(x = cx ?: throw IllegalArgumentException("long_press 缺少 x"),
                        y = cy ?: throw IllegalArgumentException("long_press 缺少 y"), thought = thought)
                }
                "open_app" -> OpenApp(
                    appName = (map["app_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("open_app 缺少 app_name"),
                    thought = thought)

                "open_target" -> OpenTarget(
                    target = ((map["target"] as? String) ?: (map["app_name"] as? String) ?: "")
                        .trim().takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("open_target 缺少 target（包名 / 应用名 / 完整 URI 都行）"),
                    path = (map["path"] as? String)?.trim() ?: "",
                    thought = thought)

                "open_pwa" -> OpenPwa(
                    page = (map["page"] as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("open_pwa 缺少 page"),
                    thought = thought)

                "vibrate" -> Vibrate(
                    durationMs = (map["duration_ms"] ?: map["ms"]).let { v ->
                        ((v as? Number)?.toLong() ?: (v as? String)?.trim()?.toLongOrNull())
                            ?: Vibrate.DEFAULT_VIBRATE_MS
                    }.coerceIn(Vibrate.MIN_VIBRATE_MS, Vibrate.MAX_VIBRATE_MS),
                    thought = thought)

                "capture_screen" -> CaptureScreen(thought = thought)

                "sign_photo" -> SignPhoto(
                    path = (map["path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("sign_photo 缺少 path（照片路径）"),
                    comment = (map["comment"] as? String)?.trim() ?: "",
                    withSignature = (map["with_signature"] as? Boolean) ?: true,
                    thought = thought)

                "listen" -> Listen(
                    seconds = extractInt(map["seconds"])
                        ?: extractInt(map["duration"])
                        ?: com.anzhi.os.hardware.AnzhiMicProbe.DEFAULT_SECONDS,
                    conclusion = (map["conclusion"] as? String)?.trim() ?: "",
                    thought = thought)

                "swipe" -> extractSwipeCoords(map)?.let { c ->
                    Swipe(x1 = c[0], y1 = c[1], x2 = c[2], y2 = c[3],
                        direction = (map["direction"] as? String)?.trim().orEmpty(), thought = thought)
                } ?: Swipe(
                    direction = (map["direction"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException(
                            "swipe 一个参数都没给：要么给 x1,y1,x2,y2（0–1000 归一化），" +
                                "要么给 direction（up/down/left/right）"
                        ),
                    thought = thought)

                "back", "home", "enter", "recent", "power", "volume_up", "volume_down" ->
                    KeyEvent(key = actionType, thought = thought)

                "input_text" -> TypeText(text = requireText(map, "input_text"), thought = thought)

                "key_event" -> KeyEvent(
                    key = (map["key"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IllegalArgumentException("key_event 缺少 key（back/home/enter/recent/power/volume_up/volume_down）"),
                    thought = thought)
                "type_text" -> TypeText(text = requireText(map, "type_text"), thought = thought)

                "wait" -> {
                    val msRaw = map["duration_ms"] ?: map["duration"] ?: map["ms"]
                    val secRaw = map["seconds"]
                    val n = (msRaw ?: secRaw).let { v ->
                        (v as? Number)?.toLong() ?: (v as? String)?.trim()?.toLongOrNull()
                    }
                    val ms = when {
                        n == null -> Wait.DEFAULT_WAIT_MS
                        msRaw != null -> n
                        else -> n * 1000L
                    }.coerceIn(1L, Wait.MAX_WAIT_MS)
                    Wait(durationMs = ms, thought = thought)
                }
                "finish" -> Finish(thought = thought,
                    suggestedRoutineName = map["suggested_routine_name"] as? String,
                    suggestedRoutineIcon = map["suggested_routine_icon"] as? String)
                "fail" -> Fail(reason = (map["reason"] as? String) ?: "未知原因", thought = thought)
                "ask_user" -> AskUser(question = (map["question"] as? String) ?: thought, thought = thought)
                "handoff_user" -> HandoffUser(reason = (map["handoff_reason"] as? String) ?: thought, thought = thought)
                "note" -> Note(note = (map["note"] as? String) ?: thought, thought = thought)
                "remember" -> Remember(
                    key = (map["memory_key"] as? String) ?: "",
                    value = (map["memory_value"] as? String) ?: "",
                    category = (map["memory_category"] as? String) ?: "",
                    thought = thought)
                "list_apps" -> ListApps(keyword = (map["keyword"] as? String) ?: "", thought = thought)
                "save_routine" -> SaveRoutine(
                    routineName = (map["routine_name"] as? String) ?: "",
                    routineIcon = (map["routine_icon"] as? String) ?: "⚡",
                    routineInstruction = map["routine_instruction"] as? String,
                    scheduleType = map["schedule_type"] as? String,
                    scheduleTime = map["schedule_time"] as? String,
                    scheduleRepeat = map["schedule_repeat"] as? String,
                    scheduleInterval = extractInt(map["schedule_interval"]),
                    scheduleLocation = map["schedule_location"] as? String,
                    scheduleOnEnter = map["schedule_on_enter"] as? Boolean,
                    thought = thought)
                // ── 安知专属 ──
                "speak" -> Speak(

                    text = requireText(map, "speak"),
                    voice = (map["voice"] as? String) ?: "",
                    emotion = (map["emotion"] as? String) ?: "neutral",
                    thought = thought)
                "query_memory" -> QueryMemory(
                    query = (map["query"] as? String) ?: "",
                    category = (map["category"] as? String) ?: "",
                    limit = extractInt(map["limit"]) ?: 10,
                    thought = thought)
                "log_mood" -> LogMood(
                    score = extractInt(map["score"]) ?: 5,
                    label = (map["label"] as? String) ?: "",
                    note = (map["note"] as? String) ?: "",
                    thought = thought)

                "call" -> Call(
                    number = ((map["number"] as? String)
                        ?: (map["phone"] as? String)
                        ?: (map["tel"] as? String)
                        ?: "").trim(),
                    thought = thought)

                "set_alarm" -> SetAlarm(
                    hour = extractInt(map["hour"]) ?: -1,
                    minute = extractInt(map["minute"]) ?: 0,
                    label = (map["label"] as? String) ?: (map["message"] as? String) ?: "",
                    isTimer = extractBool(map["timer"]) || (map["type"] as? String) == "timer",
                    timerSeconds = extractInt(map["seconds"]) ?: 0,
                    skipUi = extractBool(map["skip_ui"]),
                    thought = thought)

                "create_note" -> CreateNote(
                    subject = (map["subject"] as? String) ?: (map["title"] as? String) ?: "",
                    text = ((map["text"] as? String)
                        ?: (map["note"] as? String)
                        ?: (map["content"] as? String)
                        ?: "").trim(),
                    thought = thought)

                "send_sms" -> SendSms(
                    to = ((map["to"] as? String)
                        ?: (map["number"] as? String)
                        ?: (map["phone"] as? String)
                        ?: "").trim(),
                    body = ((map["body"] as? String)
                        ?: (map["text"] as? String)
                        ?: (map["message"] as? String)
                        ?: "").trim(),
                    thought = thought)

                "add_event" -> AddEvent(
                    title = ((map["title"] as? String) ?: (map["summary"] as? String) ?: "").trim(),
                    beginMs = extractLong(map["begin_ms"])
                        ?: extractLong(map["begin"])
                        ?: 0L,
                    durationMinutes = extractInt(map["duration_minutes"])
                        ?: extractInt(map["minutes"]) ?: 60,
                    location = (map["location"] as? String) ?: "",
                    description = (map["description"] as? String) ?: "",
                    allDay = extractBool(map["all_day"]),
                    thought = thought)

                "navigate" -> Navigate(
                    destination = ((map["destination"] as? String)
                        ?: (map["to"] as? String)
                        ?: (map["address"] as? String)
                        ?: (map["query"] as? String)
                        ?: "").trim(),
                    mode = ((map["mode"] as? String) ?: "drive").trim(),
                    lat = extractDouble(map["lat"]),
                    lon = extractDouble(map["lon"]) ?: extractDouble(map["lng"]),
                    thought = thought)

                "media_control" -> MediaControl(
                    command = ((map["command"] as? String)
                        ?: (map["action"] as? String)
                        ?: "toggle").trim().lowercase(),
                    thought = thought)

                "torch" -> Torch(
                    on = extractBool(map["on"]) || (map["state"] as? String) == "on",
                    thought = thought)

                "set_volume" -> SetVolume(
                    stream = ((map["stream"] as? String) ?: "media").trim().lowercase(),
                    percent = extractInt(map["percent"]) ?: extractInt(map["volume"]),
                    ringerMode = ((map["ringer_mode"] as? String)
                        ?: (map["mode"] as? String) ?: "").trim().lowercase(),
                    thought = thought)

                "clipboard" -> Clipboard(
                    command = ((map["command"] as? String)
                        ?: (map["action"] as? String) ?: "read").trim().lowercase(),
                    text = ((map["text"] as? String) ?: (map["content"] as? String) ?: ""),
                    thought = thought)

                "share_or_open" -> ShareOrOpen(
                    command = ((map["command"] as? String)
                        ?: (map["action"] as? String) ?: "open").trim().lowercase(),
                    text = ((map["text"] as? String) ?: (map["content"] as? String) ?: ""),
                    url = ((map["url"] as? String) ?: (map["link"] as? String) ?: "").trim(),
                    title = ((map["title"] as? String) ?: (map["subject"] as? String) ?: ""),
                    thought = thought)

                "find_contact" -> FindContact(
                    query = ((map["query"] as? String)
                        ?: (map["name"] as? String) ?: "").trim(),
                    thought = thought)

                "set_brightness" -> SetBrightness(
                    percent = extractInt(map["percent"]) ?: extractInt(map["level"]) ?: -1,
                    thought = thought)

                "device_status" -> DeviceStatus(
                    what = ((map["what"] as? String) ?: "all").trim().lowercase(),
                    thought = thought)

                "read_info_board" -> ReadInfoBoard(
                    kind = ((map["kind"] as? String) ?: "").trim().lowercase(),
                    thought = thought)

                "where_am_i" -> WhereAmI(thought = thought)

                "recent_notifications" -> RecentNotifications(
                    limit = (extractInt(map["limit"]) ?: 10).coerceIn(1, 50),
                    thought = thought)

                "app_info" -> AppInfo(
                    query = ((map["query"] as? String)
                        ?: (map["package"] as? String)
                        ?: (map["name"] as? String) ?: "").trim(),
                    thought = thought)

                "open_app_settings" -> OpenAppSettings(
                    packageName = ((map["package_name"] as? String)
                        ?: (map["package"] as? String)
                        ?: (map["app"] as? String) ?: "").trim(),
                    thought = thought)

                "take_photo" -> TakePhoto(
                    lens = ((map["lens"] as? String)
                        ?: (map["camera"] as? String) ?: "back").trim().lowercase(),
                    thought = thought)

                "look_gallery" -> LookGallery(
                    query = ((map["query"] as? String)
                        ?: (map["keyword"] as? String) ?: "").trim(),
                    limit = (extractInt(map["limit"]) ?: 20).coerceIn(1, 100),
                    thought = thought)

                "body_read" -> BodyRead(
                    what = ((map["what"] as? String)
                        ?: (map["kind"] as? String) ?: "all").trim().lowercase(),
                    thought = thought)

                "look_track" -> LookTrack(
                    limit = (extractInt(map["limit"]) ?: 200).coerceIn(1, 1000),
                    thought = thought)

                else -> Fail(reason = "未知动作类型: $actionType", thought = thought)
            }
        }
    }
}
