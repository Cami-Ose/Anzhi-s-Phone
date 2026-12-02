package com.anzhi.os

import android.service.contentcapture.ContentCaptureService
import android.util.Log
import android.view.contentcapture.ContentCaptureContext
import android.view.contentcapture.ContentCaptureEvent
// ⚠️ 这个类在 `android.view.contentcapture`，**不在** `android.ser…
import android.view.contentcapture.ContentCaptureSessionId

/** 安知当系统的 ContentCaptureService —— `SYSTEM_ENTRIES_PLAN.md` … */
class AnzhiContentCaptureService : ContentCaptureService() {

    companion object {
        private const val TAG = "AnzhiContentCapture"

        /** 事件落审计库的间隔。 */
        private const val AUDIT_EVERY = 200
    }

    private val audit by lazy { AnzhiAuditLog(applicationContext) }

    /** 只活在内存里，进程重启归零 —— 它是"这条链通没通"的读数，不是要留存的数据。 */
    @Volatile private var sessionCount = 0
    @Volatile private var eventCount = 0

    override fun onConnected() {
        Log.i(TAG, "系统连上了安知的 ContentCapture 服务")
        audit.log("content_capture_connected", "")
    }

    override fun onCreateContentCaptureSession(
        context: ContentCaptureContext,
        sessionId: ContentCaptureSessionId
    ) {
        sessionCount++
        Log.i(TAG, "新的捕获会话 #$sessionCount（id=$sessionId）")
        audit.log("content_capture_session", "n=$sessionCount")
    }

    override fun onContentCaptureEvent(
        sessionId: ContentCaptureSessionId,
        event: ContentCaptureEvent
    ) {
        eventCount++
        val len = event.text?.length ?: 0

        if (eventCount <= 20 || eventCount % AUDIT_EVERY == 0) {
            Log.i(TAG, "捕获事件 #$eventCount type=${event.type} 文本长度=$len")
        }
        if (eventCount % AUDIT_EVERY == 0) {
            audit.log("content_capture_events", "n=$eventCount lastType=${event.type} lastLen=$len")
        }
    }

    override fun onDestroyContentCaptureSession(sessionId: ContentCaptureSessionId) {
        Log.i(TAG, "捕获会话结束（id=$sessionId），累计 $eventCount 条事件")
        audit.log("content_capture_session_end", "sessions=$sessionCount events=$eventCount")
    }
}
