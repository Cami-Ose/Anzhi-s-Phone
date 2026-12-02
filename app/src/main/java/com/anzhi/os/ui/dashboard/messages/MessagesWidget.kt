package com.anzhi.os.ui.dashboard.messages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.dashboard.InfoBoardEntry
import com.anzhi.os.ui.dashboard.MessageItem
import com.anzhi.os.ui.components.CornerCard
import com.anzhi.os.ui.theme.*

/** 消息 Widget — 显示重要通知和安知消息。 */
@Composable
fun MessagesWidget(
    messages: List<MessageItem> = emptyList(),
    loaded: Boolean = false
) {
    CornerCard(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
    ) {
        Column {
            Text(
                text = "消息",
                style = AnzhiTypography.widgetTitle,
                color = AnzhiTextTertiary
            )
            Spacer(Modifier.height(4.dp))

            if (messages.isEmpty()) {
                Text(
                    text = if (loaded) "没有新消息" else "消息还没接上",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiTextTertiary
                )
            } else {
                messages.take(3).forEach { msg ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp)
                    ) {
                        val nameColor = when {
                            msg.isAnzhiMessage -> AnzhiPrimary
                            msg.isImportant -> AnzhiAccentOrange
                            else -> AnzhiTextSecondary
                        }
                        Text(
                            text = msg.sender + "：",
                            style = AnzhiTypography.bodySmall,
                            color = nameColor
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            text = msg.text,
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

/**
 * 信息板 Widget — 取件码 / 验证码，每条一个复制按钮。
 *
 * 验证码**不自动写剪贴板**：她可能刚复制了别的东西。点了才写。
 */
@Composable
fun InfoBoardWidget(
    entries: List<InfoBoardEntry> = emptyList(),
    onConsume: (InfoBoardEntry) -> Unit = {}
) {
    if (entries.isEmpty()) return

    val context = LocalContext.current

    CornerCard(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
    ) {
        Column {
            Text(
                text = "信息板",
                style = AnzhiTypography.widgetTitle,
                color = AnzhiTextTertiary
            )
            Spacer(Modifier.height(4.dp))

            entries.take(5).forEach { entry ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = entry.headline(),
                            style = AnzhiTypography.bodySmall,
                            color = AnzhiTextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        entry.subline()?.let {
                            Text(
                                text = it,
                                style = AnzhiTypography.bodySmall,
                                color = AnzhiTextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    CopyChip(
                        label = entry.code,
                        isVerify = entry.isVerify,
                        onClick = {
                            copyToClipboard(context, entry.code)
                            onConsume(entry)
                        }
                    )
                }
            }
        }
    }
}

/** 那颗「点了就写剪贴板」的按钮。 */
@Composable
private fun CopyChip(
    label: String,
    isVerify: Boolean,
    onClick: () -> Unit
) {
    val tint = if (isVerify) AnzhiAccentOrange else AnzhiAccentGreen
    Box(
        modifier = Modifier
            .background(tint.copy(alpha = 0.14f), RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp)
    ) {
        Text(
            text = label,
            style = AnzhiTypography.bodySmall,
            color = tint
        )
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("安知信息板", text))
}
