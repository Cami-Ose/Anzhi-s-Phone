package com.anzhi.os.ui.dashboard.calendar

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.dashboard.CalendarEvent
import com.anzhi.os.ui.components.CornerCard
import com.anzhi.os.ui.theme.*
import java.util.*

/** 日历 Widget — 显示即将到来的日程。 */
@Composable
fun CalendarWidget(
    events: List<CalendarEvent> = emptyList(),
    loaded: Boolean = false
) {
    CornerCard(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
    ) {
        Column {
            Text(
                text = "日历",
                style = AnzhiTypography.widgetTitle,
                color = AnzhiTextTertiary
            )
            Spacer(Modifier.height(4.dp))

            if (events.isEmpty()) {
                Text(
                    text = if (loaded) "今天没有日程" else "日程还没接上",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiTextTertiary
                )
            } else {
                events.take(4).forEach { event ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        Text(
                            text = formatEventTime(event),
                            style = AnzhiTypography.bodySmall,
                            color = AnzhiAccentCyan,
                            maxLines = 1,
                            modifier = Modifier.width(76.dp)
                        )
                        Text(
                            text = event.title,
                            style = AnzhiTypography.bodySmall,
                            color = AnzhiTextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
}

private fun formatEventTime(event: CalendarEvent): String {
    if (event.allDay) return "全天"

    val cal = Calendar.getInstance().apply { timeInMillis = event.startTime }
    val label = dayLabel(event.startTime)
    val time = String.format(Locale.US, "%02d:%02d",
        cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    return if (label.isEmpty()) time else "$label $time"
}

/** 当天不标，明后天才标 —— 卡片上四个位置，今天的分不清哪个是今天的。 */
private fun dayLabel(startMs: Long): String {
    val now = Calendar.getInstance()
    val target = Calendar.getInstance().apply { timeInMillis = startMs }
    val days = daysBetween(now, target)
    return when (days) {
        0L -> ""
        1L -> "明天"
        2L -> "后天"
        else -> "${target.get(Calendar.MONTH) + 1}/${target.get(Calendar.DAY_OF_MONTH)}"
    }
}

private fun daysBetween(from: Calendar, to: Calendar): Long {
    val a = Calendar.getInstance().apply {
        timeInMillis = from.timeInMillis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    val b = Calendar.getInstance().apply {
        timeInMillis = to.timeInMillis
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }
    return (b.timeInMillis - a.timeInMillis) / 86_400_000L
}
