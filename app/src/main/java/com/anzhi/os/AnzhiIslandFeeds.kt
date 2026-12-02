package com.anzhi.os

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.telephony.TelephonyManager
import android.util.Log

/**
 * 什么事件该上岛。
 *
 * 只做"翻译"：把安知已有的几条通路，拼成一行字写进 `anzhi_island_event`，
 * SystemUI 那半边读这个键（跨进程只能走 Settings.Secure）。
 * **不新开监听**——通话、电量、说话三条都接在现成的钩子上，
 * 再挂一份 `TelephonyCallback` 会和 `AnzhiWakeManager` 的通话机打架。
 */
object AnzhiIslandFeeds {

    private const val TAG = "AnzhiIslandFeeds"

    private const val ID_SPEAK = "anzhi.speak"
    private const val ID_CALL = "system.call"
    private const val ID_CHARGE = "system.charge"
    private const val ID_LOWBATT = "system.lowbattery"

    /** 跟 SystemUI 的 `AnzhiIslandPriority` 对齐。 */
    private const val PRIO_LOW = 10
    private const val PRIO_NORMAL = 20
    private const val PRIO_HIGH = 30

    /** SystemUI 认这个 id 就把岛收回去（`AnzhiIslandFeeds.ID_DISMISS`）。 */
    private const val ID_DISMISS = "__dismiss__"

    /** 说完之后等这么久再收台，连着说下一段就能接上，岛不闪。 */
    private const val SPEAK_END_DELAY_MS = 700L

    /** 字段分隔，跟 `AnzhiIslandState.SEP` 一致。 */
    private const val SEP = '\u0001'

    private val handler = Handler(Looper.getMainLooper())

    private var app: Context? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var callCallback: android.telephony.TelephonyCallback? = null
    private var lastCallState = TelephonyManager.CALL_STATE_IDLE
    private var callStartedAt = 0L
    private var speaking = false

    /** 上一次真正写出去的事件行，用来把流式说话里重复的那些挡掉。 */
    private var lastEventLine = ""

    /** 当前挂着那条事件的 id、优先级、是否常驻。低优先级的插不进来。 */
    private var curId = ""
    private var curPriority = PRIO_LOW
    private var curSticky = false

    /** 低电只报一次，回血或插电才重置 —— 否则每掉 1% 岛就弹一遍。 */
    private var lowBattShown = false

    /** 音乐页那个 WebView，只有它在的时候才往岛上递媒体状态。 */
    private var player: android.webkit.WebView? = null

    /** 播放器桥自己的 Context —— 不依赖 [app]，那样拔掉音乐页时也注销得掉。 */
    private var playerContext: Context? = null
    private var playerPoll: Runnable? = null
    private var cmdObserver: android.database.ContentObserver? = null
    private var lastSnapshot = ""
    private var lastStamp = ""

    private var lastPct = -1
    private var lastCharging = false

    fun start(context: Context) {
        if (app != null) return
        app = context.applicationContext
        registerBattery()
        registerCall()
        Log.i(TAG, "岛的数据源已接上（通话 / 充电 / 低电 / 说话）")
    }

    fun stop() {
        unregisterBattery()
        unregisterCall()
        detachPlayer()
        app = null
        speaking = false
        handler.removeCallbacks(endSpeakTask)
        lowBattShown = false
        lastCallState = TelephonyManager.CALL_STATE_IDLE
        callStartedAt = 0L
        lastEventLine = ""
        curId = ""
        curPriority = PRIO_LOW
        curSticky = false
        // 「刚插上」比的是上一次的状态。留着旧值的话，重启后
        // 第一次收到广播会以为状态没变，充电事件就不出来了
        lastPct = -1
        lastCharging = false
    }

    // ==== 播放器桥（音乐页 ↔ 灵动岛）====

    /**
     * 音乐页开了：开始轮询 DOM，把歌名/歌手/进度/歌词写进 `anzhi_island_media`。
     *
     * 播放器虽然已经有 `navigator.mediaSession`（SystemUI 那边能直接读系统会话拿到播放态），
     * 但歌词和播放模式在 `MediaMetadata` 里没有，只能靠这条键补。两边进程不同，
     * 中间走 `Settings.Secure`。
     */
    fun attachPlayer(context: Context, webView: android.webkit.WebView) {
        detachPlayer()
        player = webView
        lastSnapshot = ""
        lastStamp = ""
        playerContext = context.applicationContext
        watchCommands(context.applicationContext)
        val r = object : Runnable {
            override fun run() {
                pollPlayer()
                handler.postDelayed(this, PLAYER_POLL_MS)
            }
        }
        playerPoll = r
        handler.postDelayed(r, PLAYER_POLL_MS)
        Log.i(TAG, "播放器桥已接上")
    }

    fun detachPlayer() {
        playerPoll?.let { handler.removeCallbacks(it) }
        playerPoll = null
        val o = cmdObserver
        val ctx = playerContext
        if (o != null && ctx != null) {
            runCatching { ctx.contentResolver.unregisterContentObserver(o) }
        }
        // 页面关了就把那条快照抹掉，否则岛会一直挂着最后那首歌
        if (ctx != null) {
            lastSnapshot = ""
            lastStamp = ""
            writeMedia(ctx, "")
        }
        cmdObserver = null
        playerContext = null
        player = null
    }

    private fun pollPlayer() {
        val wv = player ?: return
        val ctx = playerContext ?: return
        val cb = android.webkit.ValueCallback<String> { value ->
            val raw = unwrapJsString(value)
            if (raw == null) {
                // 页面没就绪或脚本没跑起来：把旧快照抹掉，别让岛挂着幽灵歌
                if (lastSnapshot.isNotEmpty()) {
                    lastSnapshot = ""
                    lastStamp = ""
                    writeMedia(ctx, "")
                }
            } else {
                // 暂停时整行只有时间戳在变，光比整行会漏写
                val stamp = raw.substringAfterLast('|')
                val changed = raw != lastSnapshot || stamp != lastStamp
                lastSnapshot = raw
                lastStamp = stamp
                if (changed) writeMedia(ctx, raw)
            }
        }
        wv.evaluateJavascript(JS_SNAPSHOT, cb)
    }

    private fun writeMedia(ctx: Context, raw: String) {
        runCatching {
            android.provider.Settings.Secure.putString(ctx.contentResolver, KEY_MEDIA, raw)
        }.onFailure {
            Log.w(TAG, "写媒体键失败: ${it.javaClass.simpleName} ${it.message}")
        }
    }

    /** `evaluateJavascript` 回的是带引号的 JSON 字符串字面量，脱掉外层引号和转义。 */
    private fun unwrapJsString(v: String?): String? {
        if (v.isNullOrEmpty() || v == "null") return null
        val s = v.trim()
        if (s.length < 2 || s.first() != '"' || s.last() != '"') return s
        return try {
            org.json.JSONTokener(s).nextValue() as? String
        } catch (e: Exception) {
            s.substring(1, s.length - 1)
        }
    }

    private fun watchCommands(context: Context) {
        val resolver = context.contentResolver
        val o = object : android.database.ContentObserver(handler) {
            override fun onChange(selfChange: Boolean, uri: android.net.Uri?) {
                drainCommand()
            }

            override fun onChange(
                selfChange: Boolean,
                uris: Collection<android.net.Uri>,
                flags: Int,
            ) {
                drainCommand()
            }

            private fun drainCommand() {
                val cmd = try {
                    android.provider.Settings.Secure.getString(resolver, KEY_CMD)
                } catch (e: Exception) {
                    null
                }
                if (cmd.isNullOrBlank()) return
                runCatching {
                    android.provider.Settings.Secure.putString(resolver, KEY_CMD, "")
                }
                fireCommand(cmd)
            }
        }
        try {
            resolver.registerContentObserver(
                android.provider.Settings.Secure.getUriFor(KEY_CMD), false, o,
            )
            cmdObserver = o
            Log.i(TAG, "命令键观察者已挂上")
        } catch (e: Exception) {
            Log.w(TAG, "命令键观察者挂不上: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 岛上的四个按钮 → 播放器页面上那四个真按钮的 `click()`。 */
    private fun fireCommand(raw: String) {
        // 岛那边在命令后面跟了递增序号（同一个词连写两次不会触发观察者），
        // 这里剥掉再认
        val cmd = raw.substringBefore(':').trim()
        val wv = player ?: run {
            // 页面没开就没有可点的按钮。记一笔，免得排查时以为命令丢了
            Log.i(TAG, "命令 $cmd 没有播放器页面，忽略")
            return
        }
        val id = when (cmd) {
            "toggle" -> "pcPlayBtn"
            "next" -> "pcNextBtn"
            "prev" -> "pcPrevBtn"
            "mode" -> "pcModeBtn"
            else -> {
                Log.w(TAG, "不认识的命令：$cmd")
                return
            }
        }
        // 页面可能还在加载，按钮还没渲染出来。回一句结果，别静默失败
        val cb = android.webkit.ValueCallback<String> { r ->
            if (r == null || r == "null" || r == "0") {
                Log.w(TAG, "命令 $cmd 没点到 #$id（页面还没渲染出按钮）")
            }
        }
        wv.evaluateJavascript(
            "(function(){var b=document.getElementById('$id');if(!b)return 0;b.click();return 1;})();",
            cb,
        )
    }

    // ==== 说话 ====

    /** 安知开口时岛亮一下，让她一眼看得见它在说话。 */
    fun onSpeakStart(text: String) {
        speaking = true
        if (text.isBlank()) return
        // 连着说好几段时，上一段刚收完下一段就来了。
        // 收台排得晚一点，下一段开口就能把它取消掉，岛不用收了再弹。
        // 放在 isBlank 之后：空文本不发事件，撤掉收台任务的话岛就永远收不回去了
        handler.removeCallbacks(endSpeakTask)
        postEvent(
            id = ID_SPEAK,
            title = "安知",
            detail = text.replace('\n', ' ').trim(),
            accent = 0xFF8B5CF6.toInt(),
            priority = PRIO_NORMAL,
        )
    }

    fun onSpeakEnd() {
        speaking = false
        handler.removeCallbacks(endSpeakTask)
        handler.postDelayed(endSpeakTask, SPEAK_END_DELAY_MS)
    }

    private val endSpeakTask = object : Runnable {
        override fun run() {
            if (speaking) return
            dismissEvent(ID_SPEAK)
        }
    }

    // ==== 事件通道（说话 / 通话 / 充电 / 低电 → SystemUI 那颗岛）====

    /**
     * 往 `anzhi_island_event` 写一条，SystemUI 的 `AnzhiIslandFeeds` 读到就上岛。
     *
     * 字段顺序跟 `AnzhiIslandState.encode()` 一致：`id\u0001标题\u0001详情\u0001优先级\u0001常驻\u0001进度\u0001accent`。
     */
    private fun postEvent(
        id: String,
        title: String,
        detail: String = "",
        accent: Int,
        priority: Int,
        sticky: Boolean = false,
        progress: Float? = null,
    ) {
        val ctx = app
        if (ctx == null) {
            Log.w(TAG, "没有 Context，事件上不了岛：$id")
            return
        }
        // 正在显示的那条优先级更高时，低优先级的插不进来。
        // 不挡的话 Secure 里就被充电、低电这类覆盖了，SystemUI 重读时看到的是插播那条。
        // 判据要跟岛那边一样：不看常驻与否，只看优先级 —— 两边的账不能各算各的
        if (priority < curPriority && id != ID_DISMISS) {
            Log.i(TAG, "事件被高优先级挡下：$id ($priority < $curPriority)")
            return
        }
        val line = listOf(
            id,
            title.replace(SEP, ' ').replace('\n', ' '),
            detail.replace(SEP, ' ').replace('\n', ' '),
            priority.toString(),
            if (sticky) "1" else "0",
            progress?.toString() ?: "",
            accent.toString(),
        ).joinToString(SEP.toString())
        // 说话是流式来的，一秒可能叫好几次。同一条不必重复写，
        // 否则 SystemUI 那边每次都当成新事件重绘，岛上的字一直在闪
        if (line == lastEventLine) return
        try {
            android.provider.Settings.Secure.putString(
                ctx.contentResolver, KEY_EVENT, line,
            )
            // 写成功才记下来。写失败还记的话，下一条同样的内容就再也进不去了
            lastEventLine = line
            curId = id
            curPriority = priority
            curSticky = sticky
            Log.i(TAG, "事件上岛：$id")
        } catch (e: Exception) {
            Log.w(TAG, "事件上岛失败（$id）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** 收掉 [id] 那条事件。它已经不是当前那条时什么都不做 —— 说话结束时不能把通话收掉。 */
    private fun dismissEvent(id: String) {
        val ctx = app ?: return
        if (curId.isNotEmpty() && curId != id) {
            Log.i(TAG, "要收的是 $id，当前是 $curId，不动")
            return
        }
        // 必须写满 7 段：SystemUI 的 `AnzhiIslandState.decode` 少于 7 段直接当非法丢掉。
        // 第 2 段带上目标 id，岛上认了才收
        val line = listOf(
            ID_DISMISS, id, "", PRIO_NORMAL.toString(), "0", "", "0",
        ).joinToString(SEP.toString())
        try {
            android.provider.Settings.Secure.putString(
                ctx.contentResolver, KEY_EVENT, line,
            )
            // 收完之后把去重记录清掉，下一条同样的事件才写得进来
            lastEventLine = ""
            curId = ""
            curPriority = PRIO_LOW
            curSticky = false
            Log.i(TAG, "收事件：$id")
        } catch (e: Exception) {
            Log.w(TAG, "收事件失败（$id）: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    // ==== 通话 ====

    private fun registerCall() {
        val ctx = app ?: return
        if (callCallback != null) return
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return
        val cb = object : android.telephony.TelephonyCallback(),
            android.telephony.TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onCallState(state)
            }
        }
        try {
            tm.registerTelephonyCallback(ctx.mainExecutor, cb)
            callCallback = cb
            Log.i(TAG, "通话态监听已挂上")
        } catch (e: SecurityException) {
            Log.w(TAG, "通话态挂不上，岛上不会有通话计时（${e.message}）")
        } catch (e: Exception) {
            Log.w(TAG, "通话态挂不上: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun unregisterCall() {
        val ctx = app ?: return
        val cb = callCallback ?: return
        runCatching {
            ctx.getSystemService(TelephonyManager::class.java)?.unregisterTelephonyCallback(cb)
        }
        callCallback = null
    }

    private val tickCall = object : Runnable {
        override fun run() {
            if (callStartedAt <= 0L) return
            val secs = (System.currentTimeMillis() - callStartedAt) / 1000
            postEvent(
                id = ID_CALL,
                title = "通话中",
                detail = formatDuration(secs),
                accent = 0xFF66BB6A.toInt(),
                priority = PRIO_HIGH,
                sticky = true,
            )
            handler.postDelayed(this, 1_000L)
        }
    }

    private fun onCallState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> {
                // 通话中插播：停掉计时刷新（岛上显示改由这条事件接），
                // 但 callStartedAt 要留着 —— 第一通的时长还没结算
                handler.removeCallbacks(tickCall)
                postEvent(
                    id = ID_CALL,
                    title = "来电",
                    detail = "响铃中",
                    accent = 0xFF66BB6A.toInt(),
                    priority = PRIO_HIGH,
                    sticky = true,
                )
            }

            TelephonyManager.CALL_STATE_OFFHOOK -> {
                // 插播那通变成接通时，lastCallState 是 RINGING，
                // 但 callStartedAt 还指着第一通 —— 只有它空着才是新通话
                if (callStartedAt == 0L) {
                    callStartedAt = System.currentTimeMillis()
                }
                // tickCall 自己会 postDelayed，先撤掉旧的，免得跑出两条刷新链
                handler.removeCallbacks(tickCall)
                handler.post(tickCall)
            }

            TelephonyManager.CALL_STATE_IDLE -> {
                if (lastCallState != TelephonyManager.CALL_STATE_IDLE) {
                    callStartedAt = 0L
                    handler.removeCallbacks(tickCall)
                    dismissEvent(ID_CALL)
                }
            }
        }
        lastCallState = state
    }

    private fun formatDuration(secs: Long): String {
        // 系统时间被改小时差会是负数，格式化出来是 `-1:-30` 这种
        val safe = secs.coerceAtLeast(0L)
        val m = safe / 60
        val s = safe % 60
        // 固定 Locale：某些语言下 %d 会出非 ASCII 数字，写进 Secure 再解回来就成乱码
        return if (m >= 60) {
            val h = m / 60
            String.format(java.util.Locale.ROOT, "%d:%02d:%02d", h, m % 60, s)
        } else {
            String.format(java.util.Locale.ROOT, "%02d:%02d", m, s)
        }
    }

    // ==== 电量 ====

    private fun registerBattery() {
        val ctx = app ?: return
        if (batteryReceiver != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                val i = intent ?: return
                val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                if (level < 0 || scale <= 0) return
                val pct = level * 100 / scale
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                onBattery(pct, charging, status == BatteryManager.BATTERY_STATUS_FULL)
            }
        }
        try {
            // 粘性广播不带 export 标志：`RECEIVER_NOT_EXPORTED` 会把系统发的
            // ACTION_BATTERY_CHANGED 一起滤掉，电量就再也收不到了。
            // 注册那一刻系统立刻把当前电量投一次
            ctx.registerReceiver(r, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            batteryReceiver = r
        } catch (e: Exception) {
            Log.w(TAG, "电量监听挂不上: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun unregisterBattery() {
        val ctx = app ?: return
        val r = batteryReceiver ?: return
        runCatching { ctx.unregisterReceiver(r) }
        batteryReceiver = null
    }

    private fun onBattery(pct: Int, charging: Boolean, full: Boolean) {
        // 插上/拔下那一刻报一次，其余只记状态
        val justPlugged = charging && !lastCharging
        val justUnplugged = !charging && lastCharging
        lastPct = pct
        lastCharging = charging
        if (charging) lowBattShown = false

        if (justPlugged) {
            postEvent(
                id = ID_CHARGE,
                title = if (full) "已充满" else "正在充电",
                detail = "$pct%",
                accent = 0xFFFFD54F.toInt(),
                priority = PRIO_LOW,
                progress = pct / 100f,
            )
            return
        }
        if (justUnplugged) {
            postEvent(
                id = ID_CHARGE,
                title = "已拔下电源",
                detail = "$pct%",
                accent = 0xFF9E9E9E.toInt(),
                priority = PRIO_LOW,
                progress = pct / 100f,
            )
            return
        }
        if (pct <= 15 && !charging && !lowBattShown) {
            lowBattShown = true
            postEvent(
                id = ID_LOWBATT,
                title = "电量低",
                detail = "$pct%",
                accent = 0xFFEF5350.toInt(),
                priority = PRIO_HIGH,
                progress = pct / 100f,
            )
        } else if (pct > 15) {
            lowBattShown = false
        }
    }

    // ==== 播放器桥用的常量 ====

    private const val PLAYER_POLL_MS = 1_000L

    /** SystemUI 那半边读这个键（`AnzhiMediaWatcher.KEY_MEDIA`）。 */
    private const val KEY_MEDIA = "anzhi_island_media"

    /** SystemUI 那半边读这个键（`AnzhiIslandFeeds.KEY_EVENT`）：一行事件。 */
    private const val KEY_EVENT = "anzhi_island_event"

    /** SystemUI 写、这边读：岛上按了哪个键。 */
    private const val KEY_CMD = "anzhi_island_cmd"

    /**
     * 一次抓齐：`歌名|歌手|播放中|当前位置|总长|当前歌词|播放模式`。
     *
     * 全部从公开 DOM 取 —— 播放器的函数都在 IIFE 里，`evaluateJavascript` 够不着，
     * 所以不碰 `_lp`，只读渲染出来的那几个节点。
     *
     * 播放中是三态：`1` 在放、`0` 暂停、`?` 认不出（图标不在或路径变了）。
     * `?` 交给上层用媒体会话兜底，不要当成暂停。
     */
    private const val JS_SNAPSHOT = """
(function(){
  var t=document.getElementById('pcTitle');
  var a=document.getElementById('pcArtist');
  var fill=document.getElementById('pcProgressFill');
  var timer=document.getElementById('pcTimer');
  var dur=document.getElementById('pcDuration');
  var inner=document.getElementById('lyricsInner');
  var modeBtn=document.getElementById('pcModeBtn');
  var playIcon=document.getElementById('pcPlayIcon');

  var title=t?t.textContent.trim():'';
  if(title==='—')title='';
  var artist=a?a.textContent.trim():'';
  if(artist==='—')artist='';

  var lyric='';
  if(inner){
    for(var i=0;i<inner.children.length;i++){
      var c=inner.children[i];
      if(c.className&&(' '+c.className+' ').indexOf(' active ')>-1){lyric=c.textContent.trim();break;}
    }
  }

  // 播放态看播放键图标。认得出两个图标之一才算数，认不出报 '?'（不知道），
  // 别静默报 false —— 那会让岛把"认不出来"当成"已经暂停"
  var playing='?';
  if(playIcon){
    var d=playIcon.getAttribute('d')||'';
    if(d.indexOf('M6 19h4')===0)playing='1';
    else if(d.indexOf('M8 5v14')===0)playing='0';
  }

  function parseClock(s){
    if(!s)return 0;
    var p=s.split(':');
    if(p.length===3)return (+p[0])*3600+(+p[1])*60+(+p[2]);
    if(p.length===2)return (+p[0])*60+(+p[1]);
    return 0;
  }

  // 下面两个字段要毫秒：Kotlin 那边拿 elapsedRealtime() 算漂移，单位得对上
  var posMs=parseClock(timer?timer.textContent:'')*1000;
  var totalMs=parseClock(dur?dur.textContent:'')*1000;
  if(totalMs<=0&&fill&&fill.style.width){
    var w=parseFloat(fill.style.width);
    if(w>0&&posMs>0){totalMs=Math.round(posMs*100/w);}
  }

  var mode='order';
  if(modeBtn){
    var tt=modeBtn.title||'';
    if(tt.indexOf('单曲')>-1)mode='single';
    else if(tt.indexOf('随机')>-1)mode='shuffle';
  }

  // 竖线是字段分隔符，歌名/歌手/歌词里出现会把整行拆错
  function clean(s){return (s||'').replace(/\|/g,'/').replace(/[\r\n]/g,' ');}
  // 第 8 段是写入时刻（墙钟毫秒）：进程被杀时键会留在原处，
  // SystemUI 靠它判断这条还剩不剩效
  return [clean(title),clean(artist),playing,posMs,totalMs,clean(lyric),mode,Date.now()].join('|');
})();
"""
}
