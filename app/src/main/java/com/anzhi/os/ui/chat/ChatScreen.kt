package com.anzhi.os.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.components.AnzhiStatusBar
import com.anzhi.os.ui.theme.*
import kotlinx.coroutines.launch

/** 聊天全屏 — 消息列表 + 输入框 + 侧栏手势。 */
@Composable
fun ChatScreen(
    state: ChatState,
    onSendMessage: () -> Unit = {},
    onTextChange: (String) -> Unit = {},
    onSwitchSession: (String) -> Unit = {},
    onNewSession: () -> Unit = {},
    onToggleSidebar: () -> Unit = {},
    onClose: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val messageCount = state.messages.size
    LaunchedEffect(messageCount) {
        if (messageCount > 0) {
            listState.animateScrollToItem(messageCount - 1)
        }
    }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {

        Column(
            modifier = Modifier
                .fillMaxSize()

                .pointerInput(state.sidebarOpen) {
                    var accumulated = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { accumulated = 0f },
                        onHorizontalDrag = { change, dragAmount ->
                            accumulated += dragAmount
                            change.consume()
                        },
                        onDragEnd = {
                            when {
                                accumulated > 120f && !state.sidebarOpen -> onToggleSidebar()
                                accumulated < -120f && state.sidebarOpen -> onToggleSidebar()
                            }
                        }
                    )
                }
        ) {

            AnzhiStatusBar(
                sidePadding = 16.dp,
                timeText = null,   
                batteryPercent = state.batteryPercent,
                batteryCharging = state.batteryCharging,
                wifiOn = state.wifiOn,
                dndOn = state.dndOn
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "≡",
                    style = AnzhiTypography.pixelTitle,
                    color = AnzhiTextSecondary,
                    modifier = Modifier
                        .padding(end = 8.dp)

                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onToggleSidebar() }
                        .pointerInput(Unit) {
                            detectHorizontalDragGestures(
                                onDragEnd = { onToggleSidebar() },
                                onHorizontalDrag = { change, _ -> change.consume() }
                            )
                        }
                )
                Text(
                    text = "与安知聊天",
                    style = AnzhiTypography.pixelSubtitle,
                    color = AnzhiTextPrimary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "✕",
                    style = AnzhiTypography.body,
                    color = AnzhiTextSecondary,
                    modifier = Modifier

                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onClose() }
                        .padding(8.dp)
                )
            }

            if (!state.vpsConfigured) {

                Text(

                    text = "还没接上大脑：网关地址和令牌尚未填全 · 点这里去「接入」→",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiAccentOrange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AnzhiAccentOrange.copy(alpha = 0.12f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onOpenSettings() }
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (state.messages.isEmpty()) {

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "给安知发条消息吧~\n长按电源键或在这里输入",
                            style = AnzhiTypography.body,
                            color = AnzhiTextTertiary,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    items(
                        items = state.messages,
                        key = { it.id }
                    ) { msg ->
                        MessageBubble(message = msg)
                    }

                    if (state.status == ChatStatus.THINKING) {
                        item {
                            TypingIndicator(visible = true)
                        }
                    }
                }
            }

            ChatInput(
                text = state.inputText,
                onTextChange = onTextChange,
                onSend = onSendMessage,
                locked = state.inputLocked || state.status == ChatStatus.LOCKED
            )
        }

        AnimatedVisibility(
            visible = state.sidebarOpen,
            enter = slideInHorizontally(
                initialOffsetX = { -it },
                animationSpec = tween(300)
            ),
            exit = slideOutHorizontally(
                targetOffsetX = { -it },
                animationSpec = tween(250)
            ),
            modifier = Modifier.align(Alignment.CenterStart)
        ) {
            ChatSidebar(
                sessions = state.sessions,
                currentSessionId = state.currentSessionId,
                onSwitchSession = onSwitchSession,
                onNewSession = onNewSession,
                onClose = onToggleSidebar,
                onOpenSettings = onOpenSettings
            )
        }
    }
}
