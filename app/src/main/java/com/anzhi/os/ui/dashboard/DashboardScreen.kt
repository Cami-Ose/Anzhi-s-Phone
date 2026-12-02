package com.anzhi.os.ui.dashboard

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.components.*
import com.anzhi.os.ui.controlpanel.ControlPanel
import com.anzhi.os.ui.dashboard.calendar.CalendarWidget
import com.anzhi.os.ui.dashboard.greeting.GreetingWidget
import com.anzhi.os.ui.dashboard.messages.InfoBoardWidget
import com.anzhi.os.ui.dashboard.messages.MessagesWidget
import com.anzhi.os.ui.dashboard.todos.TodosWidget
import com.anzhi.os.ui.dashboard.weather.WeatherWidget
import com.anzhi.os.ui.drawer.AppDrawer
import com.anzhi.os.ui.drawer.AppItem
import com.anzhi.os.ui.theme.*

/** 仪表盘宿主屏幕 — 组件网格 + 面板管理。 */
@Composable
fun DashboardScreen(
    state: DashboardState,
    onTogglePanel: (ActivePanel) -> Unit = {},
    onDismissTempCard: () -> Unit = {},
    onWidgetReorder: (List<String>) -> Unit = {},
    onLaunchApp: (String) -> Unit = {},
    onCloseDashboard: () -> Unit = {},
    drawerApps: List<AppItem> = emptyList(),
    onBrightnessChange: (Int) -> Unit = {},
    onVolumeChange: (Int) -> Unit = {},
    onToggleWifi: (Boolean) -> Unit = {},
    onToggleDnd: (Boolean) -> Unit = {},
    onToggleFlashlight: (Boolean) -> Unit = {},
    onToggleAutoRotate: (Boolean) -> Unit = {},
    onToggleChat: () -> Unit = {},
    onConsumeInfoBoard: (InfoBoardEntry) -> Unit = {},
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {

        GridOverlay(
            modifier = Modifier.fillMaxSize(),
            lineAlpha = 0.03f,
            gridSpacingPx = 48f
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {

                }
        ) {

            AnzhiStatusBar(
                wifiOn = state.wifiOn,
                dndOn = state.dndOn,
                batteryPercent = state.batteryPercent,
                batteryCharging = state.batteryCharging,
                locationText = state.location,
                sidePadding = 16.dp
            )

            TempOverlay(
                data = state.tempCard,
                onDismiss = onDismissTempCard
            )

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {

                for (widgetId in state.widgetOrder) {
                    when (widgetId) {
                        "greeting" -> GreetingWidget(
                            time = state.time,
                            dayOfWeek = state.dayOfWeek,
                            date = state.date,
                            overrideText = state.greetingOverride
                        )
                        "weather" -> WeatherWidget(
                            weather = state.weather
                        )
                        "messages" -> MessagesWidget(
                            messages = state.messages,
                            loaded = state.messagesLoaded
                        )
                        "infoboard" -> InfoBoardWidget(
                            entries = state.infoBoard,
                            onConsume = onConsumeInfoBoard
                        )
                        "calendar" -> CalendarWidget(
                            events = state.calendar,
                            loaded = state.calendarLoaded
                        )
                        "todos" -> TodosWidget(
                            todos = state.todos,
                            loaded = state.todosLoaded
                        )
                        "tempcard" -> TempCardWidget(
                            cards = state.tempCards,
                            onDismiss = onDismissTempCard
                        )
                    }
                }
                Spacer(Modifier.height(80.dp))  
            }
        }

        // ── 面板覆盖层 ──

        AnimatedVisibility(
            visible = state.activePanel == ActivePanel.CONTROL,
            enter = slideInVertically(
                initialOffsetY = { it },
                animationSpec = tween(300)
            ),
            exit = slideOutVertically(
                targetOffsetY = { it },
                animationSpec = tween(250)
            ),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            ControlPanel(
                wifiOn = state.wifiOn,
                dndOn = state.dndOn,
                brightness = state.brightness,
                volume = state.volume,
                bodyConnected = state.bodyConnected,
                batteryPercent = state.batteryPercent,
                flashlightOn = state.flashlightOn,
                autoRotateOn = state.autoRotateOn,
                onToggleWifi = onToggleWifi,
                onToggleDnd = onToggleDnd,
                onToggleFlashlight = onToggleFlashlight,
                onToggleAutoRotate = onToggleAutoRotate,
                onBrightnessChange = onBrightnessChange,
                onVolumeChange = onVolumeChange,
                onClose = { onTogglePanel(ActivePanel.NONE) }
            )
        }

        AnimatedVisibility(
            visible = state.activePanel == ActivePanel.DRAWER,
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
            AppDrawer(
                apps = drawerApps,
                onLaunchApp = onLaunchApp,
                onClose = { onTogglePanel(ActivePanel.NONE) }
            )
        }
    }
}

/** 临时卡片组件（仪表盘内迷你版） */
@Composable
private fun TempCardWidget(
    cards: List<TempCardData>,
    onDismiss: () -> Unit
) {
    if (cards.isEmpty()) return

    CornerCard(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
    ) {
        Column {
            Text(
                text = "临时消息",
                style = AnzhiTypography.widgetTitle,
                color = AnzhiTextTertiary
            )
            Spacer(Modifier.height(4.dp))
            cards.take(3).forEach { card ->
                Text(
                    text = card.title + "：${card.text}",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiTextSecondary,
                    maxLines = 2
                )
                Spacer(Modifier.height(2.dp))
            }
        }
    }
}
