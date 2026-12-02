package com.anzhi.os.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.anzhi.os.R
import com.anzhi.os.ui.theme.AnzhiAccentOrange
import com.anzhi.os.ui.theme.AnzhiColors
import com.anzhi.os.ui.theme.AnzhiTypography
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val BATTERY_CRITICAL = 15
private const val BATTERY_LOW = 30
private const val BATTERY_MEDIUM = 50

/** 电量档位。 */
private enum class BatteryLevel { CHARGING, CRITICAL, LOW, MEDIUM, FULL }

/** 安知状态栏 — 时间 · 位置 · WiFi · 电量。 */
@Composable
fun AnzhiStatusBar(
    timeText: String? = null,
    locationText: String = "",
    wifiOn: Boolean = false,
    batteryPercent: Int = 50,
    batteryCharging: Boolean = false,
    dndOn: Boolean = false,
    sidePadding: Dp = 16.dp,
    modifier: Modifier = Modifier
) {

    var ticked by remember { mutableStateOf(currentTime()) }
    if (timeText == null) {
        LaunchedEffect(Unit) {
            while (true) {
                val now = Calendar.getInstance()
                ticked = currentTime()
                delay(60_000L - (now.get(Calendar.SECOND) * 1000L + now.get(Calendar.MILLISECOND)))
            }
        }
    }
    val time = timeText ?: ticked

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = sidePadding, vertical = 6.dp)
            .statusBarsPadding(),  
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {

        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = time,
                style = AnzhiTypography.statusTime,
                color = AnzhiColors.wifiOn
            )
            if (locationText.isNotBlank()) {
                Text(
                    text = locationText,
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiColors.wifiOn.copy(alpha = 0.7f)
                )
            }
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (dndOn) {
                StatusIcon(
                    iconRes = R.drawable.ic_dnd,
                    tint = AnzhiColors.dndOn,
                    contentDesc = "勿扰模式"
                )
            }

            StatusIcon(
                iconRes = if (wifiOn) R.drawable.ic_wifi else R.drawable.ic_wifi_off,
                tint = if (wifiOn) AnzhiColors.wifiOn else Color.Gray,
                contentDesc = if (wifiOn) "WiFi 已连接" else "WiFi 已断开"
            )

            BatteryIndicator(
                percent = batteryPercent,
                charging = batteryCharging
            )
        }
    }
}

@Composable
private fun StatusIcon(
    iconRes: Int,
    tint: Color,
    contentDesc: String
) {
    Icon(
        painter = painterResource(id = iconRes),
        contentDescription = contentDesc,
        tint = tint,
        modifier = Modifier.size(18.dp)
    )
}

@Composable
private fun BatteryIndicator(
    percent: Int,
    charging: Boolean
) {

    val level = when {
        charging -> BatteryLevel.CHARGING
        percent <= BATTERY_CRITICAL -> BatteryLevel.CRITICAL
        percent <= BATTERY_LOW -> BatteryLevel.LOW
        percent <= BATTERY_MEDIUM -> BatteryLevel.MEDIUM
        else -> BatteryLevel.FULL
    }
    val tint = when (level) {
        BatteryLevel.CHARGING -> AnzhiColors.batteryCharging
        BatteryLevel.CRITICAL, BatteryLevel.LOW -> AnzhiColors.batteryLow
        BatteryLevel.MEDIUM -> AnzhiAccentOrange
        BatteryLevel.FULL -> AnzhiColors.batteryGood
    }
    val iconRes = when (level) {
        BatteryLevel.CHARGING -> R.drawable.ic_battery_charging
        BatteryLevel.CRITICAL, BatteryLevel.LOW -> R.drawable.ic_battery_low
        BatteryLevel.MEDIUM -> R.drawable.ic_battery_medium
        BatteryLevel.FULL -> R.drawable.ic_battery_full
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = "电量 $percent%",
            tint = tint,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(2.dp))
        Text(
            text = "$percent%",
            style = AnzhiTypography.bodySmall,
            color = tint
        )
    }
}

private fun currentTime(): String {
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
}
