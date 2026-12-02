package com.anzhi.os.action

/* ---- 系统原子能力：闹钟/短信/日程/手电筒/音量/剪贴板/亮度/导航（自 ActionExecutor） ---- */

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.util.Log
import android.view.InputEvent
import android.view.KeyEvent
import android.hardware.input.InputManager
import com.anzhi.os.AnzhiManagerService

private const val TAG = "ActionExecutor"

private fun briefErr(e: Throwable): String {
    val t = e.javaClass.simpleName.ifBlank { "throwable" }
    val m = e.message?.takeIf { it.isNotBlank() } ?: return t
    return "$t: $m"
}

internal fun setAlarm(context: Context, action: AnzhiAction.SetAlarm): Pair<Boolean, String> {
    if (action.isTimer) {
        if (action.timerSeconds <= 0) {
            return false to "定时器没定：seconds 要大于 0（收到 ${action.timerSeconds}）"
        }
        val intent = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(android.provider.AlarmClock.EXTRA_LENGTH, action.timerSeconds)
            if (action.label.isNotBlank()) {
                putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, action.label)
            }
            putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, action.skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return launchSystem(context, intent, "定时器") {
            val m = action.timerSeconds / 60
            val s = action.timerSeconds % 60
            val human = if (s == 0) "${m} 分钟" else "${m} 分 ${s} 秒"
            "定时器已设：$human${if (action.label.isNotBlank()) "（${action.label}）" else ""}"
        }
    }

    if (action.hour !in 0..23) {
        return false to "闹钟没定：hour 要在 0–23（收到 ${action.hour}）"
    }
    if (action.minute !in 0..59) {
        return false to "闹钟没定：minute 要在 0–59（收到 ${action.minute}）"
    }
    val intent = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
        putExtra(android.provider.AlarmClock.EXTRA_HOUR, action.hour)
        putExtra(android.provider.AlarmClock.EXTRA_MINUTES, action.minute)
        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, action.skipUi)
        if (action.label.isNotBlank()) {
            putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, action.label)
        }
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val hhmm = String.format(java.util.Locale.US, "%02d:%02d", action.hour, action.minute)
    return launchSystem(context, intent, "闹钟") {
        "闹钟已设：$hhmm${if (action.label.isNotBlank()) "（${action.label}）" else ""}"
    }
}

/**
 * 起一个系统意图，把「有没有应用接」跟「起没起来」分开报。
 *
 * `startActivity` 抛 `ActivityNotFoundException` 是「没人接」，
 * 别的异常是「接了但炸了」—— 两个都笼统说成「失败」会查不出该装什么。
 */
internal fun launchSystem(
    context: Context,
    intent: Intent,
    what: String,
    success: () -> String,
): Pair<Boolean, String> {
    return try {
        context.startActivity(intent)
        Log.i(TAG, "$what 意图已发出")
        true to success()
    } catch (e: android.content.ActivityNotFoundException) {
        Log.w(TAG, "$what 没人接: ${briefErr(e)}")
        false to "${what}没成：本机没有应用接这个意图（${intent.action}）"
    } catch (e: Exception) {
        Log.w(TAG, "$what 失败: ${briefErr(e)}")
        false to "${what}没成：${briefErr(e)}"
    }
}

/**
 * 建备忘录 —— 先试 `ACTION_CREATE_NOTE`，没人接就落进安知自己的记事板。
 *
 * 本机实测（10-15 只读探针）：**没有备忘录 App 接 `ACTION_CREATE_NOTE`**。
 * 所以这条不能只发意图就算完 —— 没人接等于内容丢了，退回本机库至少存下来。
 */
internal fun createNote(context: Context, action: AnzhiAction.CreateNote): Pair<Boolean, String> {
    if (action.text.isBlank()) {
        return false to "备忘录没建：正文为空"
    }

    val intent = Intent("android.intent.action.CREATE_NOTE").apply {
        putExtra(android.content.Intent.EXTRA_TITLE, action.subject)
        putExtra(android.content.Intent.EXTRA_TEXT, action.text)
        setType("text/plain")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val sent = launchSystem(context, intent, "备忘录") {
        "备忘录已交给系统应用：${action.text.take(60)}"
    }
    if (sent.first) return sent

    // 没人接 —— 退到本机库，别让内容丢
    val id = AnzhiLocalStore.of(context).addNote(
        if (action.subject.isBlank()) action.text
        else "${action.subject}：${action.text}"
    )
    return if (id > 0) {
        Log.i(TAG, "备忘录落本机库: id=$id")
        true to "没有备忘录应用接手，已存进安知记事板：${action.text.take(60)}"
    } else {
        false to "备忘录没存上：系统没有备忘录应用，本机库也写失败"
    }
}

/**
 * 发短信 —— `ACTION_SENDTO` + `smsto:`。
 *
 * ⚠️ 这条**只把内容预填进短信 App**，最后那一下「发送」由她按。
 * 不代按，是因为发出去收不回来，而号码对不对只有她知道。
 */
internal fun sendSms(context: Context, action: AnzhiAction.SendSms): Pair<Boolean, String> {
    val separators = " -()./　\t"
    val number = action.to.filter { it !in separators }.trim()
    if (number.isEmpty()) {
        return false to "短信没发：号码为空"
    }
    if (action.body.isBlank()) {
        return false to "短信没发：正文为空"
    }

    val intent = Intent(Intent.ACTION_SENDTO).apply {
        data = android.net.Uri.parse("smsto:$number")
        putExtra("sms_body", action.body)
        putExtra(Intent.EXTRA_TEXT, action.body)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    val masked = if (number.length > 4) "***" + number.takeLast(4) else number
    return launchSystem(context, intent, "短信") {
        "短信已预填到 $masked（${action.body.length} 字）—— 正文在输入框里，" +
            "最后那下发送要她自己按"
    }
}

/**
 * 写日程 —— `CalendarContract` 插入。
 *
 * 写之前要先挑一个可写日历：没有 `CALENDAR_ID` 插不进去，
 * 而挑哪个日历（本机 / 某个账户）会影响她在别处看不看得到，所以优先本机日历。
 */
internal fun addEvent(context: Context, action: AnzhiAction.AddEvent): Pair<Boolean, String> {
    if (action.title.isBlank()) return false to "日程没建：标题为空"
    if (action.beginMs <= 0) return false to "日程没建：开始时间没给（begin_ms）"

    val cr = context.contentResolver
    val calId = pickWritableCalendar(context, cr)
        ?: return false to "日程没建：本机没有可写日历（要在系统日历里先建一个账户/本地日历）"

    val durationMs = action.durationMinutes.coerceAtLeast(1) * 60_000L
    val values = android.content.ContentValues().apply {
        put(android.provider.CalendarContract.Events.CALENDAR_ID, calId)
        put(android.provider.CalendarContract.Events.TITLE, action.title)
        put(android.provider.CalendarContract.Events.DESCRIPTION, action.description)
        put(android.provider.CalendarContract.Events.EVENT_LOCATION, action.location)
        if (action.allDay) {
            put(android.provider.CalendarContract.Events.ALL_DAY, 1)
            put(android.provider.CalendarContract.Events.DTSTART, action.beginMs)
            put(android.provider.CalendarContract.Events.DTEND, action.beginMs + 24 * 3600_000L)
        } else {
            put(android.provider.CalendarContract.Events.DTSTART, action.beginMs)
            put(android.provider.CalendarContract.Events.DTEND, action.beginMs + durationMs)
        }
        put(android.provider.CalendarContract.Events.EVENT_TIMEZONE,
            java.util.TimeZone.getDefault().id)
    }

    return try {
        val uri = cr.insert(android.provider.CalendarContract.Events.CONTENT_URI, values)
        if (uri == null) {
            false to "日程没建：插入返回空（可能缺 WRITE_CALENDAR）"
        } else {
            val fmt = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
            val when_ = fmt.format(java.util.Date(action.beginMs))
            Log.i(TAG, "日程已建: $when_ ${action.title.take(40)}")
            true to "日程已建：$when_ ${action.title}" +
                if (action.durationMinutes > 0) "（${action.durationMinutes} 分钟）" else ""
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "日程没建：缺 WRITE_CALENDAR")
        false to "日程没建：缺 WRITE_CALENDAR 权限"
    } catch (e: Exception) {
        Log.w(TAG, "日程没建: ${briefErr(e)}")
        false to "日程没建：${briefErr(e)}"
    }
}

/** 挑一个能写的日历。优先本机（`ACCOUNT_TYPE` 为空那种），其次任一可写。 */
internal fun pickWritableCalendar(context: Context, cr: android.content.ContentResolver): Long? {
    val projection = arrayOf(
        android.provider.CalendarContract.Calendars._ID,
        android.provider.CalendarContract.Calendars.ACCOUNT_TYPE,
    )
    val selection = "${android.provider.CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ?"
    val args = arrayOf(
        android.provider.CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString()
    )
    var fallback: Long? = null
    try {
        cr.query(
            android.provider.CalendarContract.Calendars.CONTENT_URI,
            projection, selection, args, null
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val type = c.getString(1)
                // 本机日历（没有账户）最稳 —— 写进去她在哪台设备都看得见
                if (type.isNullOrBlank() || type == "LOCAL") return id
                if (fallback == null) fallback = id
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "查可写日历失败: ${briefErr(e)}")
    }
    return fallback
}

/**
 * 导航 / 看地图 —— 先高德，再百度，最后 `geo:` 兜底。
 *
 * 有经纬度就走「精确点」，只有名字就走「搜索名字」——
 * 这两个在不同 App 里是不同的入口，混用会打开一个空地图。
 */
internal fun navigate(context: Context, action: AnzhiAction.Navigate): Pair<Boolean, String> {
    val dest = action.destination
    val hasPoint = action.lat != null && action.lon != null
    if (dest.isBlank() && !hasPoint) {
        return false to "导航没开：既没目的地也没坐标"
    }

    val mode = when (action.mode.lowercase()) {
        "walk", "walking", "步行" -> "walk"
        "bike", "bicycling", "骑行" -> "ride"
        "bus", "transit", "公交" -> "bus"
        else -> "drive"
    }

    val candidates = ArrayList<Pair<String, android.net.Uri>>()

    if (hasPoint) {
        val lat = action.lat!!; val lon = action.lon!!
        candidates.add("高德" to android.net.Uri.parse(
            "androidamap://navi?sourceApplication=anzhi&lat=$lat&lon=$lon&dev=0&style=2"))
        candidates.add("百度" to android.net.Uri.parse(
            "baidumap://map/direction?destination=$lat,$lon&mode=$mode&coord_type=wgs84"))
    }
    if (dest.isNotBlank()) {
        val enc = android.net.Uri.encode(dest)
        candidates.add("高德" to android.net.Uri.parse(
            "androidamap://keywordNavi?sourceApplication=anzhi&keyword=$enc&style=2"))
        candidates.add("百度" to android.net.Uri.parse(
            "baidumap://map/direction?destination=$enc&mode=$mode"))
        candidates.add("geo" to android.net.Uri.parse(
            "geo:0,0?q=$enc"))
    }

    for ((name, uri) in candidates) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Log.i(TAG, "导航经 $name 打开: ${dest.take(30)}")
            return true to "已用${name}打开导航：${dest.ifBlank { "${action.lat},${action.lon}" }}"
        } catch (e: android.content.ActivityNotFoundException) {
            // 这家没装，试下一家
        } catch (e: Exception) {
            Log.w(TAG, "导航经 $name 失败: ${briefErr(e)}")
        }
    }
    return false to "导航没开：高德/百度/地图都没接手（${dest.take(40)}）"
}

/**
 * 播放控制 —— 直接发 media key 事件。
 *
 * 为什么不找某个播放器 App：`MediaSession` 是系统级的，
 * 发出去由**当前活跃的那个**接收，不用知道她在听什么。
 */
internal fun mediaControl(context: Context, rawCommand: String): Pair<Boolean, String> {
    val command = rawCommand.lowercase().trim()
    val (keyCode, label) = when (command) {
        "play" -> KeyEvent.KEYCODE_MEDIA_PLAY to "播放"
        "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE to "暂停"
        "toggle", "play_pause", "playpause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE to "播放/暂停"
        "next" -> KeyEvent.KEYCODE_MEDIA_NEXT to "下一首"
        "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS to "上一首"
        "stop" -> KeyEvent.KEYCODE_MEDIA_STOP to "停止"
        else -> return false to
            "播放控制没做：不认识的命令 '$rawCommand'（要 play/pause/toggle/next/prev/stop）"
    }

    val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
        ?: return false to "播放控制没做：拿不到 InputManager"

    return try {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
        im.injectInputEvent(down, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
        im.injectInputEvent(up, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
        Log.i(TAG, "媒体键已发: $label")
        true to "已发$label"
    } catch (e: Exception) {
        Log.w(TAG, "播放控制失败: ${briefErr(e)}")
        false to "播放控制没做成：${briefErr(e)}"
    }
}

/**
 * 手电筒 —— `CameraManager.setTorchMode`。
 *
 * 不用 `Camera` 的 torch 参数：那要先 open 相机，会占住硬件、还可能在别的 App 用相机时失败。
 * `setTorchMode` 是专门的开关接口，不需要打开相机预览。
 */
internal fun setTorch(context: Context, on: Boolean): Pair<Boolean, String> {
    val cm = context.getSystemService(Context.CAMERA_SERVICE) as? android.hardware.camera2.CameraManager
        ?: return false to "手电筒没做成：拿不到 CameraManager"

    return try {
        val id = cm.cameraIdList.firstOrNull { camId ->
            cm.getCameraCharacteristics(camId)
                .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return false to "手电筒没做成：这台机没有带闪光灯的摄像头"

        cm.setTorchMode(id, on)
        Log.i(TAG, "手电筒 ${if (on) "开" else "关"}")
        true to if (on) "手电筒已开" else "手电筒已关"
    } catch (e: Exception) {
        Log.w(TAG, "手电筒失败: ${briefErr(e)}")
        false to "手电筒没做成：${briefErr(e)}"
    }
}

/**
 * 音量 / 铃声模式。
 *
 * 静音和音量是两条不同的路：`setStreamVolume` 只改某个流的大小，
 * `setRingerMode` 才真的把手机变成静音/震动。别用一个顶另一个。
 */
internal fun setVolume(context: Context, action: AnzhiAction.SetVolume): Pair<Boolean, String> {
    val am = context.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        ?: return false to "音量没调成：拿不到 AudioManager"

    val outs = ArrayList<String>()

    if (action.ringerMode.isNotBlank()) {
        val mode = when (action.ringerMode) {
            "silent", "静音", "mute" -> android.media.AudioManager.RINGER_MODE_SILENT
            "vibrate", "震动", "振动" -> android.media.AudioManager.RINGER_MODE_VIBRATE
            "normal", "响铃", "正常" -> android.media.AudioManager.RINGER_MODE_NORMAL
            else -> return false to
                "铃声模式没改成：不认识 '${action.ringerMode}'（要 normal/silent/vibrate）"
        }
        try {
            am.ringerMode = mode
            outs.add("铃声模式→" + when (mode) {
                android.media.AudioManager.RINGER_MODE_SILENT -> "静音"
                android.media.AudioManager.RINGER_MODE_VIBRATE -> "震动"
                else -> "响铃"
            })
        } catch (e: SecurityException) {
            return false to "铃声模式没改成：被系统拒绝（${briefErr(e)}）"
        }
    }

    val pct = action.percent
    if (pct != null) {
        if (pct !in 0..100) return false to "音量没调成：percent 要在 0–100（收到 $pct）"
        val stream = when (action.stream) {
            "media", "音乐", "媒体" -> android.media.AudioManager.STREAM_MUSIC
            "ring", "铃声" -> android.media.AudioManager.STREAM_RING
            "alarm", "闹钟" -> android.media.AudioManager.STREAM_ALARM
            "notification", "通知" -> android.media.AudioManager.STREAM_NOTIFICATION
            "call", "通话" -> android.media.AudioManager.STREAM_VOICE_CALL
            else -> return false to
                "音量没调成：不认识 '${action.stream}'（要 media/ring/alarm/notification/call）"
        }
        try {
            val max = am.getStreamMaxVolume(stream)
            val target = (max * pct / 100.0).toInt().coerceIn(0, max)
            am.setStreamVolume(stream, target, 0)
            val shown = if (max > 0) target * 100 / max else 0
            outs.add("音量→${shown}%")
        } catch (e: SecurityException) {
            return false to "音量没调成：被系统拒绝（可能在免打扰里，${briefErr(e)}）"
        }
    }

    if (outs.isEmpty()) return false to "音量没调成：percent 和 ringer_mode 都没给"
    Log.i(TAG, "音量: ${outs.joinToString("，")}")
    return true to outs.joinToString("，")
}

/**
 * 读 / 写剪贴板。
 *
 * 读的时候如果剪贴板是图片之类的非文字内容，要如实说「不是文字」，
 * 别把 `null` 说成「空的」—— 那两件事不一样。
 */
internal fun clipboardCommand(context: Context, action: AnzhiAction.Clipboard): Pair<Boolean, String> {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE)
        as? android.content.ClipboardManager
        ?: return false to "剪贴板没读成：拿不到 ClipboardManager"

    return when (action.command) {
        "read", "读" -> {
            try {
                val clip = cm.primaryClip
                if (clip == null || clip.itemCount == 0) {
                    true to "剪贴板是空的"
                } else {
                    val item = clip.getItemAt(0)
                    val text = item.text?.toString()
                        ?: item.uri?.toString()
                    if (text == null) {
                        true to "剪贴板里是${clip.description?.label ?: "非文字内容"}（读不出字符串）"
                    } else {
                        true to "剪贴板：${text.take(500)}${if (text.length > 500) "…（共 ${text.length} 字）" else ""}"
                    }
                }
            } catch (e: Exception) {
                false to "剪贴板没读成：${briefErr(e)}"
            }
        }
        "write", "写", "copy" -> {
            if (action.text.isEmpty()) return false to "剪贴板没写成：text 为空"
            try {
                cm.setPrimaryClip(
                    android.content.ClipData.newPlainText("安知", action.text)
                )
                true to "已写进剪贴板（${action.text.length} 字）"
            } catch (e: Exception) {
                false to "剪贴板没写成：${briefErr(e)}"
            }
        }
        else -> false to
            "剪贴板没做：不认识 '${action.command}'（要 read/write）"
    }
}

/**
 * 分享一段文字，或打开一个链接。
 *
 * 分享用 `ACTION_SEND` + `text/plain`，系统会弹选择器让她挑发给谁 ——
 * 这是对的：发到哪个 App 只有她知道，不该替她定。
 */
internal fun shareOrOpen(context: Context, action: AnzhiAction.ShareOrOpen): Pair<Boolean, String> {
    return when (action.command) {
        "share", "分享" -> {
            if (action.text.isBlank() && action.url.isBlank()) {
                return false to "分享没成：text 和 url 都是空的"
            }
            val payload = action.text.ifBlank { action.url }
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, payload)
                if (action.title.isNotBlank()) {
                    putExtra(Intent.EXTRA_SUBJECT, action.title)
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launchSystem(context, intent, "分享") {
                "分享面板已打开（${payload.length} 字）—— 发给哪个 App 她自己在面板里挑"
            }
        }
        "open", "打开" -> {
            val url = action.url.ifBlank { action.text }.trim()
            if (url.isBlank()) return false to "打开没成：url 是空的"
            val normalized = if ("://" in url || url.startsWith("mailto:") ||
                url.startsWith("tel:")) url else "https://$url"
            val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(normalized)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            launchSystem(context, intent, "打开链接") { "已打开：${normalized.take(80)}" }
        }
        else -> false to
            "分享/打开没做：不认识 '${action.command}'（要 share/open）"
    }
}

/**
 * 查联系人 —— 只知道名字、不知道号码时先用这个。
 *
 * 只读名字和号码，不碰别的内容。读不到（没授权）就如实说读不到，
 * 不要给一个空列表让它以为「这个人不在通讯录里」。
 */
internal fun findContact(context: Context, query: String): Pair<Boolean, String> {
    if (query.isBlank()) return false to "查联系人没成：query 为空"

    val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
    val projection = arrayOf(
        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER,
    )
    val selection = "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
    val args = arrayOf("%$query%")

    return try {
        val found = LinkedHashMap<String, String>()
        context.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
            while (c.moveToNext() && found.size < 20) {
                val name = c.getString(0)?.trim().orEmpty()
                val number = c.getString(1)?.trim().orEmpty()
                if (name.isEmpty() || number.isEmpty()) continue
                found.putIfAbsent(name, number)
            }
        }
        if (found.isEmpty()) {
            true to "通讯录里没有名字含「$query」的联系人"
        } else {
            val list = found.entries.joinToString("；") { (n, num) -> "$n：$num" }
            Log.i(TAG, "查到 ${found.size} 个联系人")
            true to "找到 ${found.size} 个：$list"
        }
    } catch (e: SecurityException) {
        Log.w(TAG, "查联系人被拒：缺 READ_CONTACTS")
        false to "通讯录没读到：缺 READ_CONTACTS 权限"
    } catch (e: Exception) {
        Log.w(TAG, "查联系人失败: ${briefErr(e)}")
        false to "通讯录没读到：${briefErr(e)}"
    }
}

/**
 * 屏幕亮度 —— `Settings.System.SCREEN_BRIGHTNESS`。
 *
 * 要 `WRITE_SETTINGS`，那是「特殊权限」，`pm grant` 不一定给得了，
 * 得她在设置里手动开。所以这里先查 `canWrite`，不行就明说怎么办，别抛异常给她看。
 */
internal fun setBrightness(context: Context, percent: Int): Pair<Boolean, String> {
    if (percent !in 0..100) {
        return false to "亮度没调成：percent 要在 0–100（收到 $percent）"
    }
    if (!android.provider.Settings.System.canWrite(context)) {
        return false to "亮度没调成：没有 WRITE_SETTINGS（这个权限要她在「设置 → 应用 → 安知 → 修改系统设置」里手动打开）"
    }

    return try {
        val cr = context.contentResolver
        // 先关自动亮度，否则手动值会被立刻覆盖回去
        android.provider.Settings.System.putInt(
            cr,
            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE,
            android.provider.Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
        )
        val value = (255 * percent / 100.0).toInt().coerceIn(0, 255)
        android.provider.Settings.System.putInt(
            cr, android.provider.Settings.System.SCREEN_BRIGHTNESS, value
        )
        Log.i(TAG, "亮度→$percent%（已关自动亮度）")
        true to "亮度已调到 $percent%（顺手关了自动亮度，不然会被盖回去）"
    } catch (e: Exception) {
        Log.w(TAG, "亮度没调成: ${briefErr(e)}")
        false to "亮度没调成：${briefErr(e)}"
    }
}

/** 查电量 / 充电 / 网络。只读，不改任何东西。 */
internal fun deviceStatus(context: Context, what: String): Pair<Boolean, String> {
    val parts = ArrayList<String>()

    if (what == "battery" || what == "all" || what.isBlank()) {
        try {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
            if (bm != null) {
                val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                val status = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_STATUS)
                val charging = when (status) {
                    android.os.BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
                    android.os.BatteryManager.BATTERY_STATUS_FULL -> "已充满"
                    android.os.BatteryManager.BATTERY_STATUS_DISCHARGING -> "在用电池"
                    android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "没充电"
                    else -> "状态未知"
                }
                parts.add("电量 ${pct}%，$charging")
            }
        } catch (e: Exception) {
            Log.w(TAG, "读电量失败: ${briefErr(e)}")
        }
    }

    if (what == "network" || what == "all" || what.isBlank()) {
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE)
                as? android.net.ConnectivityManager
            val net = cm?.activeNetwork
            val caps = cm?.getNetworkCapabilities(net)
            val kind = when {
                caps == null -> "没网"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
                else -> "别的网"
            }
            parts.add("网络 $kind")
        } catch (e: Exception) {
            Log.w(TAG, "读网络失败: ${briefErr(e)}")
        }
    }

    if (parts.isEmpty()) return false to "设备状态没读到：what 不认识（要 battery/network/all）"
    return true to parts.joinToString("，")
}

/**
 * 查信息板 —— 取件码、验证码这些从通知里抓出来的东西。
 *
 * 她问「取件码是多少」「刚才那个验证码」，靠的就是这条。
 * 板子只在内存/DB 里，读完不消费 —— 消费要她真的复制走（`consumeInfoBoardItem`）。
 */
internal fun readInfoBoard(context: Context, kind: String): Pair<Boolean, String> {
    val items = AnzhiManagerService.readInfoBoard(context)
    if (items.isEmpty()) {
        return true to "信息板是空的（最近没有抓到取件码/验证码这类东西）"
    }

    val filtered = if (kind.isBlank()) items else items.filter {
        it.optString("kind").equals(kind, ignoreCase = true)
    }
    if (filtered.isEmpty()) {
        val kinds = items.map { it.optString("kind") }.filter { it.isNotBlank() }.distinct()
        return true to "信息板里有 ${items.size} 条，但没有「$kind」这类（现有：${kinds.joinToString("/")}）"
    }

    val lines = filtered.take(10).map { o ->
        val k = o.optString("kind").ifBlank { "条目" }
        val code = o.optString("code")
        val extra = buildList {
            o.optString("station").takeIf { it.isNotBlank() }?.let { add("位置：$it") }
            o.optString("courier").takeIf { it.isNotBlank() }?.let { add("快递：$it") }
            o.optString("note").takeIf { it.isNotBlank() }?.let { add(it) }
            val ago = o.optLong("minutes_ago", -1)
            if (ago >= 0) add("${ago}分钟前")
        }.joinToString("，")
        "· $k：$code${if (extra.isBlank()) "" else "（$extra）"}"
    }
    return true to "信息板 ${filtered.size} 条：\n" + lines.joinToString("\n")
}

/**
 * 查当前在哪。
 *
 * 用后台已经在采的那个点，不临时开 GPS —— 开一次定位要几秒到几十秒，
 * 而且会亮定位图标。点的年龄会如实报出来，太旧就明说。
 */
internal fun whereAmI(context: Context): Pair<Boolean, String> {
    val snapshot = try {
        com.anzhi.os.hardware.AnzhiLocationProbe.snapshot()
    } catch (e: Exception) {
        return false to "位置没读到：${briefErr(e)}"
    }

    if (!snapshot.optBoolean("available", false)) {
        return false to "位置没读到：还没有定位点（可能定位关着、或刚开机还没采到）"
    }

    val lat = snapshot.optDouble("lat", Double.NaN)
    val lng = snapshot.optDouble("lng", Double.NaN)
    if (lat.isNaN() || lng.isNaN()) {
        return false to "位置没读到：坐标是空的"
    }

    val parts = ArrayList<String>()
    parts.add("$lat, $lng")
    snapshot.optString("state").takeIf { it.isNotBlank() }?.let { parts.add(it) }
    if (snapshot.has("speed_kmh")) {
        parts.add("约 ${snapshot.optDouble("speed_kmh")} km/h")
    }
    if (snapshot.has("accuracy_m")) {
        parts.add("精度 ${snapshot.optDouble("accuracy_m")} 米")
    }
    val age = snapshot.optLong("age_s", -1)
    if (age >= 0) {
        parts.add(if (age < 90) "${age}秒前" else "${age / 60}分钟前")
    }

    Log.i(TAG, "位置已读（age=${age}s）")
    return true to "现在在 " + parts.joinToString("，") +
        if (age > 600) "（这个点是 ${age / 60} 分钟前的，可能已经移动）" else ""
}
