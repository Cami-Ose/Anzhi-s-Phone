package com.anzhi.os.cdp

/** 工具调用描述（V1 阶段 VPS 端启用工具调用后返回）。 */
data class ToolCall(
    val id: String,
    val name: String,
    val args: String
)

/** 大脑聊天结果——文本 + 工具调用列表。 */
data class BrainChatResult(
    val text: String,
    val toolCalls: List<ToolCall>
)

/** 安知大脑供应者接口。 */
interface AnzhiBrainProvider {

    val name: String

    /** 是否为默认供应者（实现 A = true，实现 B = false） */
    val isPrimary: Boolean

    /** 向安知发送聊天请求。 */
    suspend fun chat(
        snapshot: ConversationSnapshot,
        userMessage: String,
        timeoutSeconds: Int = 60
    ): BrainChatResult?

    /** 唤醒安知（让安知自己决定是否说话）。 */
    suspend fun wake(
        snapshot: ConversationSnapshot,
        timeoutSeconds: Int = 30
    ): String?

    /** 检查供应者当前是否可用。 */
    fun isAvailable(): Boolean

    /** 释放资源。 */
    fun shutdown()
}
