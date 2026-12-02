package com.anzhi.os

import android.net.Uri
import android.service.notification.ConditionProviderService
import android.util.Log

/** 安知当系统的「勿扰条件提供者」—— `SYSTEM_ENTRIES_PLAN.md` P1 那行 */
@Suppress("DEPRECATION")
class AnzhiDndConditionProvider : ConditionProviderService() {

    companion object {
        private const val TAG = "AnzhiDndProvider"
    }

    private val audit by lazy { AnzhiAuditLog(applicationContext) }

    override fun onConnected() {
        Log.i(TAG, "系统连上了安知的勿扰条件提供者（本版只记账，不发条件 —— 口径未定）")
        audit.log("dnd_provider_connected", "")
    }

    override fun onSubscribe(conditionId: Uri) {
        Log.i(TAG, "有人订了勿扰条件：$conditionId")
        audit.log("dnd_provider_subscribe", conditionId.toString())
    }

    override fun onUnsubscribe(conditionId: Uri) {
        Log.i(TAG, "有人退了勿扰条件：$conditionId")
        audit.log("dnd_provider_unsubscribe", conditionId.toString())
    }

    override fun onRequestConditions(relevance: Int) {

        Log.i(TAG, "系统来问条件（relevance=$relevance），本版无")
        audit.log("dnd_provider_request", "relevance=$relevance")
    }
}
