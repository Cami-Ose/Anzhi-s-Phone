package com.anzhi.os.ui.drawer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.anzhi.os.ui.theme.*

/** 应用抽屉 — 左侧滑出的应用启动器。 */
data class AppItem(
    val packageName: String,
    val label: String,
    val iconRes: Int  
)

@Composable
fun AppDrawer(
    apps: List<AppItem> = emptyList(),
    onLaunchApp: (String) -> Unit = {},
    onClose: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxHeight()
            .width(280.dp)
            .background(AnzhiDrawerBg)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
        ) {

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "应用",
                    style = AnzhiTypography.pixelSubtitle,
                    color = AnzhiTextPrimary
                )
                Text(
                    text = "✕",
                    style = AnzhiTypography.body,
                    color = AnzhiTextTertiary,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onClose() }
                        .padding(4.dp)
                )
            }

            Spacer(Modifier.height(12.dp))

            if (apps.isEmpty()) {
                Text(
                    text = "读取不到已安装应用",
                    style = AnzhiTypography.bodySmall,
                    color = AnzhiTextTertiary
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {

                    items(
                        items = apps,
                        key = { it.packageName }
                    ) { app ->
                        AppIcon(
                            app = app,
                            onClick = { onLaunchApp(app.packageName) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AppIcon(
    app: AppItem,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { onClick() }
    ) {

        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(AnzhiDrawerItem),
            contentAlignment = Alignment.Center
        ) {
            if (app.iconRes != 0) {
                Icon(
                    painter = painterResource(id = app.iconRes),
                    contentDescription = app.label,
                    tint = AnzhiTextPrimary,
                    modifier = Modifier.size(28.dp)
                )
            } else {
                Text(
                    text = app.label.firstCodePointOrEmpty(),
                    style = AnzhiTypography.pixelTitle,
                    color = AnzhiTextPrimary
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = app.label,
            style = AnzhiTypography.bodySmall,
            color = AnzhiTextSecondary,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** 取首个码点（`take(1)` 按 UTF-16 码元切，emoji 会剩下半个孤立代理） */
private fun String.firstCodePointOrEmpty(): String {
    if (isEmpty()) return ""
    val cp = codePointAt(0)
    val n = Character.charCount(cp)
    return if (n > length) this else substring(0, n)
}
