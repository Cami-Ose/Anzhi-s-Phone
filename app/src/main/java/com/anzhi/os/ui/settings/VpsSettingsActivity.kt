package com.anzhi.os.ui.settings

import android.os.Bundle
import android.os.PersistableBundle
import android.os.Process
import android.telephony.CarrierConfigManager
import android.telephony.SubscriptionManager
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anzhi.os.AnzhiAuditLog
import com.anzhi.os.AnzhiBootReceiver
import com.anzhi.os.AnzhiManagerService
import com.anzhi.os.AnzhiVoiceOut
import com.anzhi.os.AnzhiWakeManager
import com.anzhi.os.VpsConfig
import com.anzhi.os.action.ActionExecutor
import com.anzhi.os.action.AnzhiAction
import com.anzhi.os.ui.theme.AnzhiTextPrimary
import com.anzhi.os.ui.theme.AnzhiTextSecondary
import com.anzhi.os.ui.theme.AnzhiTextTertiary
import com.anzhi.os.ui.theme.AnzhiTheme
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** VPS 接入设置：网关地址 + 接口令牌。 */
class VpsSettingsActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        AnzhiBootReceiver.healAccessibilitySlot(this)
        if (seedFromShellIfPresent()) return
        if (wakeFromShellIfPresent()) return
        if (smsFromShellIfPresent()) return
        if (smsKnobFromShellIfPresent()) return
        if (auditDumpFromShellIfPresent()) return
        if (selfTestFromShellIfPresent()) return
        if (uiTreeFromShellIfPresent()) return
        if (volteConfigDumpFromShellIfPresent()) return
        if (volteFromShellIfPresent()) return
        if (callSpeakFromShellIfPresent()) return
        setContent {
            AnzhiTheme {
                VpsSettingsScreen(
                    onSave = { url, token -> VpsConfig.save(this, url, token) },
                    onClear = { VpsConfig.clear(this) },
                    initialUrl = VpsConfig.rawUrl(this),
                    initialToken = VpsConfig.rawToken(this),
                    propUrl = VpsConfig.propUrl(),
                    propTokenSet = VpsConfig.propToken().isNotEmpty()
                )
            }
        }
    }

    /** 只给 adb shell 用的注入口：`adb shell am start -n com.anzhi.os/.V… */
    private fun seedFromShellIfPresent(): Boolean {
        val urlB64 = intent?.getStringExtra(EXTRA_SEED_URL_B64)
        val tokenB64 = intent?.getStringExtra(EXTRA_SEED_TOKEN_B64)
        if (urlB64 == null && tokenB64 == null) return false

        if (shellUidOrNull() == null) return false

        val url = urlB64?.let { decode(it) } ?: VpsConfig.rawUrl(this)
        val token = tokenB64?.let { decode(it) } ?: VpsConfig.rawToken(this)
        if (url.isBlank() && token.isBlank()) return false

        val ok = VpsConfig.save(this, url, token)
        Log.i(TAG, "接入信息由 shell 注入：url=${url.length} 字符，token=${token.length} 字符，落盘=$ok（正文不入日志）")
        finish()
        return true
    }

    private fun decode(b64: String): String = try {
        String(Base64.decode(b64.trim(), Base64.DEFAULT), Charsets.UTF_8).trim()
    } catch (e: IllegalArgumentException) {
        Log.w(TAG, "注入值不是合法 base64，丢弃该字段")
        ""
    }

    /** 只给 adb shell 用的"当场跑一轮真唤醒"入口 */
    private fun wakeFromShellIfPresent(): Boolean {
        if (intent?.getBooleanExtra(EXTRA_FORCE_WAKE, false) != true) return false

        val callerUid = shellUidOrNull()
        if (callerUid == null) return false

        if (AnzhiManagerService.forceWakeFromShell()) {
            Log.i(TAG, "shell 请求强制唤醒：已按测试通道放行（无视沉默冷却，is_emergency=false）")
        } else {

            Log.e(TAG, "shell 请求强制唤醒失败：ManagerService 实例不在（wakeRef=null）")
        }
        finish()
        return true
    }

    /** 只给 adb shell 用的"模拟一条来短信"入口（SIM 轨，，卡还没到货） */
    private fun smsFromShellIfPresent(): Boolean {
        val fromB64 = intent?.getStringExtra(EXTRA_SMS_TEST_FROM_B64)
        val bodyB64 = intent?.getStringExtra(EXTRA_SMS_TEST_BODY_B64)
        if (fromB64 == null && bodyB64 == null) return false

        if (shellUidOrNull() == null) return false

        val from = fromB64?.let { decode(it) }
        val body = bodyB64?.let { decode(it) }
        if (from.isNullOrBlank() || body.isNullOrBlank()) {
            Log.e(TAG, "短信测试注入缺发送方或缺正文，丢弃")
            finish()
            return true
        }

        AnzhiManagerService.feedIncomingSms(this, from, body, fromShell = true)
        Log.i(TAG, "已按测试通道注入一条模拟来短信：发送方 ${from.length} 字符、正文 ${body.length} 字符（正文不入日志；未经射频）")
        finish()
        return true
    }

    /** 只给 adb shell 用的"短信旋钮读写"入口（配套 `scripts/anzhi_sms_knobs.sh`） */
    private fun smsKnobFromShellIfPresent(): Boolean {
        val setB64 = intent?.getStringExtra(EXTRA_SMS_KNOB_SET_B64)
        val peek = intent?.getBooleanExtra(EXTRA_SMS_KNOB_PEEK, false) == true
        if (setB64 == null && !peek) return false

        if (shellUidOrNull() == null) return false

        if (setB64 != null) {
            val pair = decode(setB64)
            val eq = pair.indexOf('=')
            if (eq <= 0) {
                Log.e(TAG, "旋钮写入格式不对（要 key=value），丢弃")
            } else {
                val key = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (!AnzhiWakeManager.setSmsKnob(this, key, value)) {
                    Log.e(TAG, "旋钮 $key 写入被拒（不在白名单或值非法）")
                }
            }
        }
        if (peek) Log.i(TAG, "短信旋钮现值：${AnzhiWakeManager.peekSmsKnobs(this)}（号码已打码）")
        finish()
        return true
    }

    /** 只给 adb shell 用的"把审计日志导出来"入口 */
    private fun auditDumpFromShellIfPresent(): Boolean {
        if (intent?.getBooleanExtra(EXTRA_AUDIT_DUMP, false) != true) return false
        if (shellUidOrNull() == null) return false

        val limit = (intent?.getIntExtra(EXTRA_AUDIT_LIMIT, 300) ?: 300).coerceIn(1, 5000)
        val appContext = applicationContext
        Thread {

            var owned: AnzhiAuditLog? = null
            try {
                val log = AnzhiManagerService.sharedAuditLog ?: AnzhiAuditLog(appContext).also { owned = it }
                val rows = log.getRecent(limit)
                val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                val sb = StringBuilder()
                sb.append("# 安知审计日志导出\n")
                sb.append("# 导出时间：").append(fmt.format(Date())).append('\n')
                sb.append("# 条数：").append(rows.size).append("（请求 ").append(limit).append("）\n")
                sb.append("# 格式：时间 | action_type | payload | result\n\n")
                rows.forEach { r ->
                    val t = r["time"]?.toLongOrNull() ?: 0L
                    sb.append(fmt.format(Date(t))).append(" | ")
                        .append(r["action"] ?: "").append(" | ")
                        .append((r["payload"] ?: "").replace('\n', ' ')).append(" | ")
                        .append((r["result"] ?: "").replace('\n', ' ')).append('\n')
                }
                val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
                val out = File(dir, "anzhi_audit_dump.txt")
                out.writeText(sb.toString())
                Log.i(TAG, "审计日志已导出：${rows.size} 条 → ${out.absolutePath}")
            } catch (e: Exception) {
                Log.e(TAG, "审计日志导出失败: ${e.message}")
            } finally {
                try { owned?.close() } catch (_: Exception) {}
            }
        }.start()
        finish()
        return true
    }

    /** 只给 adb shell 用的"当场读一次 UI 树"入口。 */
    private fun uiTreeFromShellIfPresent(): Boolean {
        if (intent?.getBooleanExtra(EXTRA_UI_TREE_DUMP, false) != true) return false
        if (shellUidOrNull() == null) return false

        Thread {
            try {

                val text = com.anzhi.os.cdp.DsExecutor.readUiTreeText()
                val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                val head = "# UI 树导出 · ${fmt.format(Date())}（机时）\n" +
                    "# 与 get_ui_tree 工具同一份渲染逻辑，逐字等同模型看到的\n\n"
                val dir = getExternalFilesDir(null) ?: filesDir
                val out = File(dir, "anzhi_ui_tree.txt")
                out.writeText(head + text)

                val first = text.lineSequence().firstOrNull().orEmpty()
                Log.i(TAG, "UI 树已导出：${text.length} 字 → ${out.absolutePath}｜首行「${first.take(90)}」")
            } catch (e: Exception) {
                Log.e(TAG, "UI 树导出失败: ${e.message}")
            }
        }.start()
        finish()
        return true
    }


    private var selfDragProbe = false
    private val selfDragCount = AtomicInteger(0)
    private var selfDownX = 0f
    private var selfDownY = 0f
    private var selfMoveCount = 0

    /** 只给 adb shell 用的"动作自检"入口，我自己测注入） */
    private fun selfTestFromShellIfPresent(): Boolean {
        val b64 = intent?.getStringExtra(EXTRA_SELF_TEST_B64) ?: return false
        if (shellUidOrNull() == null) return false

        val actionList: List<AnzhiAction> = try {
            val text = decode(b64).trim()
            val objs: List<JSONObject> = if (text.startsWith("[")) {
                val a = JSONArray(text)
                (0 until a.length()).map { a.getJSONObject(it) }
            } else {
                val o = JSONObject(text)
                val inner = o.optJSONArray("actions")
                if (inner != null) (0 until inner.length()).map { inner.getJSONObject(it) } else listOf(o)
            }
            objs.map { AnzhiAction.fromMap(flattenArgs(it)) }
        } catch (e: Exception) {
            Log.e(SELF_TAG, "自检请求没解析成动作：${e.javaClass.simpleName}: ${e.message}")
            finish()
            return true
        }
        if (actionList.isEmpty()) {
            Log.e(SELF_TAG, "自检请求里一个动作都没有，丢弃")
            finish()
            return true
        }
        val action = actionList.first()
        val wantWindow = intent?.getBooleanExtra(EXTRA_SELF_TEST_WINDOW, false) == true
        val wantDrag = intent?.getBooleanExtra(EXTRA_SELF_TEST_DRAG, false) == true
        val taps = AtomicInteger(0)

        selfDragProbe = wantDrag
        Log.i(SELF_TAG, "自检已受理：type=${action.typeName} 探针窗口=$wantWindow 拖拽探针=$wantDrag（本通道不写记忆库/聊天记录/闹钟）")

        if (wantWindow || wantDrag) {
            setContent {
                AnzhiTheme {
                    SelfTestProbeScreen { x, y ->
                        val n = taps.incrementAndGet()
                        Log.i(SELF_TAG, "注入探针：窗口收到第 $n 次点击 @(${x.toInt()}, ${y.toInt()})")
                    }
                }
            }
        }

        val executor = ActionExecutor(this)

        window.decorView.post {
            Thread {
                try {
                    Thread.sleep(if (wantWindow || wantDrag) 1500L else 200L)
                    if (actionList.size == 1) {

                        val r = runBlocking { executor.executeLocked(action, description = "shell 自检 ${action.typeName}") }
                        Log.i(
                            SELF_TAG,
                            "自检结果：type=${r.actionType} success=${r.success} 探针收到点击=${taps.get()} " +
                                    "探针收到拖拽=${selfDragCount.get()} " +
                                    "用时=${r.durationMs}ms detail=${r.detail}"
                        )
                    } else {
                        var ok = 0
                        actionList.forEachIndexed { i, a ->
                            val r = runBlocking {
                                executor.executeLocked(a, description = "shell 自检序列 ${i + 1}/${actionList.size} ${a.typeName}")
                            }
                            if (r.success) ok++
                            Log.i(
                                SELF_TAG,
                                "自检结果[${i + 1}/${actionList.size}]：type=${r.actionType} success=${r.success} " +
                                        "探针收到点击=${taps.get()} 用时=${r.durationMs}ms detail=${r.detail}"
                            )

                            if (i < actionList.size - 1) Thread.sleep(700L)
                        }
                        Log.i(SELF_TAG, "自检序列结束：${actionList.size} 个动作，成功 $ok")
                    }
                } catch (e: Exception) {
                    Log.e(SELF_TAG, "自检执行异常：${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    runOnUiThread { finish() }
                }
            }.start()
        }
        return true
    }

    /** 拖拽探针（只在 shell 自检那颗别名、且 intent 带了 `anzhi_self_test_drag` 时… */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (selfDragProbe) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    selfDownX = ev.x; selfDownY = ev.y; selfMoveCount = 0
                }
                MotionEvent.ACTION_MOVE -> selfMoveCount++
                MotionEvent.ACTION_UP -> {
                    val n = selfDragCount.incrementAndGet()
                    Log.i(
                        SELF_TAG,
                        "注入探针：窗口收到第 $n 次拖拽 起点(${selfDownX.toInt()}, ${selfDownY.toInt()}) " +
                                "MOVE=$selfMoveCount 终点(${ev.x.toInt()}, ${ev.y.toInt()})"
                    )
                }
                MotionEvent.ACTION_CANCEL -> Log.i(SELF_TAG, "注入探针：窗口这串手势被系统收回了 ACTION_CANCEL @(${ev.x.toInt()}, ${ev.y.toInt()})")
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** 顶层字段原样保留；有 params 对象就并进顶层（同名覆盖）——照 DsExecutor.buildAction… */
    private fun flattenArgs(obj: JSONObject): Map<String, Any?> {
        val flat = LinkedHashMap<String, Any?>()
        obj.keys().forEach { flat[it] = jsonArgValue(obj.opt(it)) }
        obj.optJSONObject("params")?.let { p -> p.keys().forEach { flat[it] = jsonArgValue(p.opt(it)) } }
        return flat
    }

    /** org.json 值 → Kotlin 值（`JSONObject.NULL` 折成真 null，数组/对象折成本… */
    private fun jsonArgValue(value: Any?): Any? = when (value) {

        JSONObject.NULL -> null
        is JSONArray -> {
            val list = mutableListOf<Any?>()
            for (i in 0 until value.length()) list.add(jsonArgValue(value.opt(i)))
            list
        }
        is JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            val ks = value.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                m[k] = jsonArgValue(value.opt(k))
            }
            m
        }
        else -> value
    }

    /** 只给 adb shell 用的"电信 VoLTE 开关读写"入口。 */
    private fun volteFromShellIfPresent(): Boolean {
        val peek = intent?.getStringExtra(EXTRA_VOLTE_PEEK) == "true" ||
                intent?.getBooleanExtra(EXTRA_VOLTE_PEEK, false) == true
        val setB64 = intent?.getStringExtra(EXTRA_VOLTE_SET_B64)
        val clear = intent?.getBooleanExtra(EXTRA_VOLTE_CLEAR, false) == true
        if (!peek && setB64 == null && !clear) return false
        if (shellUidOrNull() == null) return false

        val wantPersistent = intent?.getBooleanExtra(EXTRA_VOLTE_PERSISTENT, false) == true

        Thread {
            try {
                val subId = resolveSubId()
                if (subId == null) {
                    Log.e(VOLTE_TAG, "拿不到 subId（卡没在？），本次不动 carrier config")
                    return@Thread
                }
                val cfg = CarrierConfigManager(applicationContext)

                if (clear) {

                    cfg.overrideConfig(subId, null)
                    Log.i(VOLTE_TAG, "已清空 override（subId=$subId）→ 出厂值")
                    voltePeek(cfg, subId, "清空后")
                } else if (setB64 != null) {
                    val pair = decode(setB64)
                    val eq = pair.indexOf('=')
                    val key = if (eq > 0) pair.substring(0, eq).trim() else ""
                    val value = if (eq > 0) pair.substring(eq + 1).trim() else ""

                    val allowed = mapOf(
                        "volte" to CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL,
                        "isim_only" to "carrier_use_isim_card_only_bool",
                        "skip_isim_domain" to "carrier_skip_check_isim_domain_for_block_ims_regi_bool",
                    )
                    val carrierKey = allowed[key]
                    if (carrierKey == null || (value != "true" && value != "false")) {
                        Log.e(VOLTE_TAG, "只接受 ${allowed.keys.joinToString("|")}=true|false，收到「$key=${value.take(16)}」，丢弃")
                    } else {
                        val on = value == "true"
                        val bundle = PersistableBundle().apply {
                            putBoolean(carrierKey, on)
                        }
                        if (wantPersistent) cfg.overrideConfig(subId, bundle, true)
                        else cfg.overrideConfig(subId, bundle)
                        Log.i(VOLTE_TAG, "已写 override：$carrierKey=$on（subId=$subId, persistent=$wantPersistent）⇒ 生没生效只认下面那行现值")

                        voltePeek(cfg, subId, "写入后")
                    }
                } else {
                    voltePeek(cfg, subId, "现值")
                }
            } catch (e: Exception) {
                Log.e(VOLTE_TAG, "carrier config 操作失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()

        finish()
        return true
    }

    /** 只给 adb shell 用的"整份 carrier config 导出"，r9）。 */
    private fun volteConfigDumpFromShellIfPresent(): Boolean {
        if (intent?.getBooleanExtra(EXTRA_VOLTE_CONFIG_DUMP, false) != true &&
            intent?.getStringExtra(EXTRA_VOLTE_CONFIG_DUMP) != "true"
        ) return false
        if (shellUidOrNull() == null) return false

        Thread {
            try {
                val subId = resolveSubId()
                if (subId == null) {

                    Log.e(VOLTE_TAG, "config 导出：拿不到 subId（卡没在？），不导出")
                    return@Thread
                }
                val cfg = CarrierConfigManager(applicationContext)
                val bundle = cfg.getConfigForSubId(subId)
                if (bundle == null) {
                    Log.e(VOLTE_TAG, "config 导出：getConfigForSubId 返回 null（subId=$subId）")
                    return@Thread
                }
                val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
                val sb = StringBuilder()
                sb.append("# carrier config 整份导出 · ${fmt.format(Date())}（机时）· subId=$subId\n")
                sb.append("# 每行 键 = 值 (类型)。这份是**合并后**的生效值，含 override 层。\n\n")
                var n = 0
                for (k in bundle.keySet().sorted()) {
                    val v = try { bundle.get(k) } catch (e: Exception) { "<取不到:${e.javaClass.simpleName}>" }
                    val shown = when (v) {
                        null -> "null"
                        is Array<*> -> v.joinToString(",")
                        is BooleanArray -> v.joinToString(",")
                        is IntArray -> v.joinToString(",")
                        is LongArray -> v.joinToString(",")
                        is DoubleArray -> v.joinToString(",")
                        else -> v.toString()
                    }
                    val t = v?.javaClass?.simpleName ?: "null"
                    sb.append("$k = $shown  ($t)\n")
                    n++
                }
                val dir = getExternalFilesDir(null) ?: filesDir
                val out = File(dir, "anzhi_carrier_config.txt")
                out.writeText(sb.toString())
                Log.i(VOLTE_TAG, "config 整份已导出：$n 个键 → ${out.absolutePath}")

                val picks = listOf(
                    CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL,
                    CarrierConfigManager.KEY_CARRIER_VOLTE_PROVISIONED_BOOL,
                    CarrierConfigManager.KEY_CARRIER_VOLTE_PROVISIONING_REQUIRED_BOOL,
                    CarrierConfigManager.KEY_CARRIER_IMS_GBA_REQUIRED_BOOL,
                    "carrier_use_isim_card_only_bool",
                    "carrier_skip_check_isim_domain_for_block_ims_regi_bool",
                    CarrierConfigManager.KEY_EDITABLE_ENHANCED_4G_LTE_BOOL,
                )
                val line = picks.joinToString(" ") {
                    val v = try { bundle.get(it) } catch (e: Exception) { null }
                    "$it=${v ?: "没设"}"
                }
                Log.i(VOLTE_TAG, "config 关键点：$line")
            } catch (e: Exception) {
                Log.e(VOLTE_TAG, "config 导出失败：${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()

        finish()
        return true
    }

    /** 读回来看得见的几项，逐条打进日志。 */
    private fun voltePeek(cfg: CarrierConfigManager, subId: Int, label: String) {
        val bundle: PersistableBundle = try {
            cfg.getConfigForSubId(subId) ?: run {
                Log.e(VOLTE_TAG, "$label：getConfigForSubId 返回 null（READ_PHONE_STATE 没授？subId=$subId）")
                return
            }
        } catch (e: Exception) {
            Log.e(VOLTE_TAG, "$label：读 config 失败 ${e.javaClass.simpleName}: ${e.message}")
            return
        }
        val volte = bundle.getBoolean(CarrierConfigManager.KEY_CARRIER_VOLTE_AVAILABLE_BOOL, false)
        val vt = bundle.getBoolean(CarrierConfigManager.KEY_CARRIER_VT_AVAILABLE_BOOL, false)
        val provisioned = bundle.getBoolean(CarrierConfigManager.KEY_CARRIER_VOLTE_PROVISIONED_BOOL, false)
        val gba = bundle.getBoolean(CarrierConfigManager.KEY_CARRIER_IMS_GBA_REQUIRED_BOOL, false)
        Log.i(VOLTE_TAG, "$label：volte=$volte vt=$vt volte_provisioned=$provisioned gba_required=$gba（subId=$subId）")

        Log.i(
            VOLTE_TAG,
            "$label：vendor 闸 " + peekKey(bundle, "carrier_use_isim_card_only_bool") + " " +
                peekKey(bundle, "carrier_skip_check_isim_domain_for_block_ims_regi_bool") + " " +
                peekKey(bundle, "carrier_volte_provisioning_required_bool"),
        )

        try {
            val tm = getSystemService(android.telephony.TelephonyManager::class.java)
            Log.i(VOLTE_TAG, "$label：network=${tm?.networkType} data=${tm?.dataNetworkType}")
        } catch (e: Exception) {
            Log.w(VOLTE_TAG, "$label：读 TelephonyManager 失败 ${e.javaClass.simpleName}")
        }
    }

    /** 键没设就说"没设"。 */
    private fun peekKey(bundle: PersistableBundle, name: String): String =
        if (!bundle.keySet().contains(name)) "$name=没设" else "$name=${bundle.getBoolean(name, false)}"

    /** 单卡机就一个活跃订阅；取不到再退回静态那个。 */
    private fun resolveSubId(): Int? {
        return try {
            val list = SubscriptionManager.from(applicationContext)
                .getActiveSubscriptionIdList()
            list.firstOrNull { it > 0 }
                ?: SubscriptionManager.getDefaultSubscriptionId().takeIf { it > 0 }
        } catch (e: Exception) {
            Log.e(VOLTE_TAG, "取 subId 异常：${e.javaClass.simpleName}: ${e.message}")
            SubscriptionManager.getDefaultSubscriptionId().takeIf { it > 0 }
        }
    }

    /** 调用方是不是 adb shell；不是则 null（几条 shell 通道共用这道闸）。 */
    private fun shellUidOrNull(): Int? {
        val callerUid = try {
            launchedFromUid
        } catch (e: RuntimeException) {
            -1
        }
        if (callerUid == Process.SHELL_UID) return callerUid
        Log.w(TAG, "拒绝非 shell 调用方（callerUid=$callerUid）；本机 adb 默认 root，先 adb unroot")
        return null
    }

    /** 只给 adb shell 用的「通话中把一句话灌进上行」入口，P1「说」那半） */
    private fun callSpeakFromShellIfPresent(): Boolean {
        val textB64 = intent?.getStringExtra(EXTRA_CALL_SPEAK_B64) ?: return false
        if (shellUidOrNull() == null) return false

        val text = decode(textB64)
        if (text.isBlank()) {
            Log.e(TAG, "通话灌音缺正文，丢弃")
            finish()
            return true
        }
        val voice = intent?.getStringExtra(EXTRA_CALL_VOICE).orEmpty()
        Log.i(TAG, "通话灌音由 shell 注入：正文 ${text.length} 字符（正文不入日志）")
        Thread {
            val ok = AnzhiVoiceOut.speakIntoCall(applicationContext, text, voice)
            Log.i(TAG, "通话灌音结果 ok=$ok（true 只代表 PCM 写进了 telephony 口，不代表对方听见）")
        }.start()
        finish()
        return true
    }

    companion object {
        private const val TAG = "VpsSettingsActivity"
        private const val SELF_TAG = "AnzhiSelfTest"
        private const val EXTRA_SEED_URL_B64 = "anzhi_seed_url_b64"
        private const val EXTRA_SEED_TOKEN_B64 = "anzhi_seed_token_b64"
        private const val EXTRA_FORCE_WAKE = "anzhi_force_wake"
        private const val EXTRA_SMS_TEST_FROM_B64 = "anzhi_sms_test_from_b64"
        private const val EXTRA_SMS_TEST_BODY_B64 = "anzhi_sms_test_body_b64"
        private const val EXTRA_SMS_KNOB_SET_B64 = "anzhi_sms_knob_set_b64"
        private const val EXTRA_SMS_KNOB_PEEK = "anzhi_sms_knob_peek"
        private const val EXTRA_SELF_TEST_B64 = "anzhi_self_test_b64"
        private const val EXTRA_SELF_TEST_WINDOW = "anzhi_self_test_window"
        private const val EXTRA_SELF_TEST_DRAG = "anzhi_self_test_drag"
        private const val EXTRA_AUDIT_DUMP = "anzhi_audit_dump"
        private const val EXTRA_AUDIT_LIMIT = "anzhi_audit_limit"

        private const val VOLTE_TAG = "AnzhiVolteBridge"
        private const val EXTRA_VOLTE_PEEK = "anzhi_volte_peek"
        private const val EXTRA_VOLTE_SET_B64 = "anzhi_volte_set_b64"
        private const val EXTRA_VOLTE_CLEAR = "anzhi_volte_clear"
        private const val EXTRA_VOLTE_PERSISTENT = "anzhi_volte_persistent"
        private const val EXTRA_UI_TREE_DUMP = "anzhi_ui_tree_dump"
        private const val EXTRA_VOLTE_CONFIG_DUMP = "anzhi_volte_config_dump"


        private const val EXTRA_CALL_SPEAK_B64 = "anzhi_call_speak_b64"
        private const val EXTRA_CALL_VOICE = "anzhi_call_voice"
    }
}

/** 注入探针窗口：整屏可点，收到点击就回调一次坐标。 */
@Composable
private fun SelfTestProbeScreen(onTap: (Float, Float) -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { offset -> onTap(offset.x, offset.y) }
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 22.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("注入自检探针", fontSize = 16.sp, color = AnzhiTextPrimary)
            Text(
                "这块屏只负责挨一下：安知（其实是它的 ActionExecutor）点在哪里，这里就打一行坐标。" +
                        "不写字典、不进聊天、关掉就没。",
                fontSize = 12.sp,
                color = AnzhiTextTertiary
            )
        }
    }
}

@Composable
private fun VpsSettingsScreen(
    initialUrl: String,
    initialToken: String,
    propUrl: String,
    propTokenSet: Boolean,
    onSave: (String, String) -> Boolean,
    onClear: () -> Boolean
) {
    var url by remember { mutableStateOf(initialUrl) }
    var token by remember { mutableStateOf(initialToken) }
    var revealToken by remember { mutableStateOf(false) }

    var savedOk by remember { mutableStateOf<Boolean?>(null) }

    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier.fillMaxSize()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp)
        ) {
            Text("VPS 接入", fontSize = 20.sp, color = AnzhiTextPrimary)
            Text(
                "换服务器或重置令牌时改这里，不用重新编译手机。",
                fontSize = 12.sp,
                color = AnzhiTextTertiary
            )

            FieldLabel("网关地址")
            LinedField(
                value = url,
                onValueChange = { url = it },
                placeholder = "https://chat.example.com",
                keyboardType = KeyboardType.Uri,
                singleLine = true
            )

            FieldLabel("接口令牌")
            Row(verticalAlignment = Alignment.CenterVertically) {
                LinedField(
                    value = token,
                    onValueChange = { token = it },
                    placeholder = "填 VPS 接口令牌",
                    keyboardType = KeyboardType.Password,
                    singleLine = true,
                    visualTransformation = if (revealToken) VisualTransformation.None
                        else PasswordVisualTransformation(),
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { revealToken = !revealToken }) {
                    Text(if (revealToken) "隐藏" else "显示", fontSize = 12.sp)
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(onClick = {
                    savedOk = onSave(url, token)
                }) { Text("保存") }
                TextButton(onClick = {
                    savedOk = onClear()
                    url = ""
                    token = ""
                }) { Text("清空") }
            }

            Text(
                when {
                    savedOk == false -> "没存进去（写盘失败）· 令牌或存储有问题，重试一次；还不行就看是不是存储满了"
                    token.isNotBlank() -> "以界面填写的令牌为准" +
                            if (savedOk == true) " · 已保存，下一条消息就用得上" else ""
                    propTokenSet -> "界面为空 · 正在用系统属性兜底（开发期后门，任何 app 都能读到，建议现在填上）"
                    else -> "还没有令牌 · 安知连 VPS 会 401，聊天退回本地模式"
                },
                fontSize = 12.sp,
                color = AnzhiTextSecondary
            )

            if (propUrl.isNotBlank()) {
                Text("出厂默认网关：$propUrl", fontSize = 12.sp, color = AnzhiTextTertiary)
            }
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(text, fontSize = 13.sp, color = AnzhiTextSecondary)
}

@Composable
private fun LinedField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    singleLine: Boolean,
    modifier: Modifier = Modifier,
    visualTransformation: VisualTransformation = VisualTransformation.None
) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        visualTransformation = visualTransformation,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        textStyle = TextStyle(fontSize = 15.sp, color = AnzhiTextPrimary),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier
            .border(
                width = 1.dp,
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.4f),
                shape = RoundedCornerShape(4.dp)
            )
            .padding(horizontal = 12.dp, vertical = 12.dp),
        decorationBox = { inner ->
            Box {
                if (value.isEmpty()) {
                    Text(placeholder, fontSize = 15.sp, color = AnzhiTextTertiary)
                }
                inner()
            }
        }
    )
}
