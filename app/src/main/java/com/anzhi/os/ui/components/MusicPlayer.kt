package com.anzhi.os.ui.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anzhi.os.R
import com.anzhi.os.ui.theme.*

/** 音乐控制器 — 控制面板内置的紧凑型音乐播放控件。 */
@Composable
fun MusicPlayer(
    title: String = "",
    artist: String = "",
    isPlaying: Boolean = false,
    progress: Float = 0f,
    albumArtRes: Int? = null,
    controlsEnabled: Boolean = false,
    onPlayPause: () -> Unit = {},
    onNext: () -> Unit = {},
    onPrev: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(AnzhiSurfaceHigh, RoundedCornerShape(12.dp))
            .padding(12.dp)
            .animateContentSize()
    ) {

        Text(
            text = when {
                title.isNotBlank() -> "♪ $title"
                controlsEnabled -> "未在播放"
                else -> "没有可控制的播放器"
            },
            style = AnzhiTypography.tempCardTitle,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = AnzhiTextPrimary
        )
        if (artist.isNotBlank()) {
            Text(
                text = artist,
                style = AnzhiTypography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = AnzhiTextTertiary
            )
        }

        Spacer(Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .clip(RoundedCornerShape(1.5.dp))
                .background(AnzhiSliderTrack)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(1.5.dp))
                    .background(AnzhiAccentCyan)
            )
        }

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {

            ControlButton(
                iconRes = R.drawable.ic_skip_previous,
                onClick = onPrev,
                enabled = controlsEnabled
            )

            ControlButton(
                iconRes = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play,
                onClick = onPlayPause,
                size = 44.dp,
                isPrimary = true,
                enabled = controlsEnabled
            )

            ControlButton(
                iconRes = R.drawable.ic_skip_next,
                onClick = onNext,
                enabled = controlsEnabled
            )
        }
    }
}

@Composable
private fun ControlButton(
    iconRes: Int,
    onClick: () -> Unit,
    size: androidx.compose.ui.unit.Dp = 36.dp,
    isPrimary: Boolean = false,
    enabled: Boolean = true
) {
    val bg = if (isPrimary && enabled) AnzhiPrimary.copy(alpha = 0.3f) else Color.Transparent
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled
            ) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = null,
            tint = if (enabled) AnzhiTextPrimary else AnzhiTextTertiary.copy(alpha = 0.4f),
            modifier = Modifier.size(size * 0.5f)
        )
    }
}
