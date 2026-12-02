package com.anzhi.os.ui.chat

/** 安知聊天状态 — 所有聊天 UI 状态集中管理。 */
data class ChatState(
    // ── 消息 ──
    val messages: List<ChatMessage> = emptyList(),

    // ── 会话 ──
    val currentSessionId: String = "",
    val sessions: List<ChatSessionInfo> = emptyList(),
    val sidebarOpen: Boolean = false,

    // ── 输入 ──
    val inputText: String = "",
    val inputLocked: Boolean = false,

    // ── 状态 ──
    val status: ChatStatus = ChatStatus.IDLE,

    // ── 系统状态（状态栏显示用） ──
    val batteryPercent: Int = 50,
    val batteryCharging: Boolean = false,
    val wifiOn: Boolean = false,
    val dndOn: Boolean = false,

    // ── VPS 接入 ──
    val vpsConfigured: Boolean = true
)

/** 聊天消息。 */
data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val timestamp: Long = System.currentTimeMillis()
)

enum class MessageRole {
    USER,        
    ANZHI,       
    SYSTEM       
}

enum class ChatStatus {
    IDLE,           
    THINKING,       
    LOCKED,         
    DISCONNECTED    
}

data class ChatSessionInfo(
    val sessionId: String,
    val title: String,
    val updatedAt: Long,
    val messageCount: Int
)
