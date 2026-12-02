package com.anzhi.os.ui.controlpanel

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.components.*
import com.anzhi.os.ui.theme.*
import kotlin.math.roundToInt

/** 控制面板 — 快速开关 + 亮度/音量滑条 + 音乐播放器。 */
@Composable
fun ControlPanel(
    wifiOn: Boolean = false,
    dndOn: Boolean = false,
    brightness: Int = 80,
    volume: Int = 60,
    bodyConnected: Boolean = false,
    batteryPercent: Int = 50,
    flashlightOn: Boolean = false,
    autoRotateOn: Boolean = false,
    onToggleWifi: (Boolean) -> Unit = {},
    onToggleDnd: (Boolean) -> Unit = {},
    onToggleFlashlight: (Boolean) -> Unit = {},
    onToggleAutoRotate: (Boolean) -> Unit = {},
    onBrightnessChange: (Int) -> Unit = {},
    onVolumeChange: (Int) -> Unit = {},
    onClose: () -> Unit = {},
    modifier: Modifier = Modifier
) {

    val quickToggles = remember(wifiOn, dndOn, flashlightOn, autoRotateOn) {
        listOf(
            ToggleItem("wifi", "WiFi", 0, wifiOn) { onToggleWifi(!wifiOn) },
            ToggleItem("bluetooth", "蓝牙", 0, false, enabled = false) {},
            ToggleItem("dnd", "勿扰", 0, dndOn) { onToggleDnd(!dndOn) },
            ToggleItem("flashlight", "手电", 0, flashlightOn) { onToggleFlashlight(!flashlightOn) },
            ToggleItem("rotate", "旋转", 0, autoRotateOn) { onToggleAutoRotate(!autoRotateOn) },
            ToggleItem("powersave", "省电", 0, false, enabled = false) {},
            ToggleItem("hotspot", "热点", 0, false, enabled = false) {},
            ToggleItem("cast", "投屏", 0, false, enabled = false) {}
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 300.dp, max = 500.dp)
            .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
            .background(AnzhiDrawerBg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {

                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(AnzhiTextTertiary)
                )
                Text(
                    text = "控制面板",
                    style = AnzhiTypography.widgetTitle,
                    color = AnzhiTextPrimary
                )
                Text(
                    text = "关闭",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiAccentCyan,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onClose() }
                        .padding(4.dp)
                )
            }

            Spacer(Modifier.height(16.dp))

            QuickToggleGrid(
                items = quickToggles,
                columns = 4
            )

            Spacer(Modifier.height(16.dp))

            SliderRow(
                label = "亮度",
                value = brightness,
                iconLeft = "☀",  
                onValueChange = onBrightnessChange
            )

            Spacer(Modifier.height(8.dp))

            SliderRow(
                label = "音量",
                value = volume,
                iconLeft = "♪",
                onValueChange = onVolumeChange
            )

            Spacer(Modifier.height(16.dp))

            MusicPlayer(
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = "电量 $batteryPercent%",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiTextTertiary
                )
                if (bodyConnected) {
                    Spacer(Modifier.width(16.dp))
                    Text(
                        text = "身体已连接",
                        style = AnzhiTypography.bodySmall,
                        color = AnzhiAccentGreen
                    )
                }
            }
        }
    }
}

@Composable
private fun SliderRow(
    label: String,
    value: Int,
    iconLeft: String,
    onValueChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {

        Text(
            text = iconLeft,
            style = AnzhiTypography.body,
            color = AnzhiTextSecondary,
            modifier = Modifier.width(28.dp)
        )
        Spacer(Modifier.width(4.dp))

        Box(
            modifier = Modifier
                .weight(1f)
                .height(40.dp)
        ) {

            HorizontalSlider(
                value = value,
                onValueChange = onValueChange
            )
        }

        Spacer(Modifier.width(8.dp))

        Text(
            text = "$value",
            style = AnzhiTypography.bodySmall,
            color = AnzhiTextPrimary,
            textAlign = TextAlign.End,
            modifier = Modifier.width(28.dp)
        )
    }
}

/** 简化水平滑块 — 用于控制面板亮度/音量调节。 */
@Composable
private fun HorizontalSlider(
    value: Int,
    onValueChange: (Int) -> Unit
) {
    fun emit(x: Float, width: Int) {
        if (width <= 0) return
        onValueChange(((x / width) * 100f).roundToInt().coerceIn(0, 100))
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = 8.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset -> emit(offset.x, size.width) }
            }
            .pointerInput(Unit) {
                detectDragGestures { change, _ ->
                    change.consume()
                    emit(change.position.x, size.width)
                }
            }
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(3.dp))
                .background(AnzhiSliderTrack)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(value / 100f)
                    .clip(RoundedCornerShape(3.dp))
                    .background(AnzhiSliderProgress)
            )
        }
    }
}

