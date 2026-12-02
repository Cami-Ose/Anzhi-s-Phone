package com.anzhi.os.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.anzhi.os.R

/** 安知手机 字体方案。 */

private var _pixelFontFamily: FontFamily? = null

/** 获取像素字体族。 */
@Composable
fun pixelFontFamily(): FontFamily {
    if (_pixelFontFamily == null) {
        _pixelFontFamily = try {
            FontFamily(Font(R.font.fusion_pixel, FontWeight.Normal))
        } catch (_: Exception) {
            FontFamily.Monospace
        }
    }
    return _pixelFontFamily!!
}

object AnzhiTypography {

    /** 超大像素时间（锁屏）— fusion-pixel 72sp */
    val lockTime: TextStyle @Composable get() = TextStyle(
        color = AnzhiTextPrimary,
        fontFamily = pixelFontFamily(),
        fontSize = 72.sp,
        fontWeight = FontWeight.Normal,
        letterSpacing = 4.sp,
    )

    val pixelTitle: TextStyle @Composable get() = TextStyle(
        color = AnzhiTextPrimary,
        fontFamily = pixelFontFamily(),
        fontSize = 24.sp,
        fontWeight = FontWeight.Normal,
    )

    val pixelSubtitle: TextStyle @Composable get() = TextStyle(
        color = AnzhiTextSecondary,
        fontFamily = pixelFontFamily(),
        fontSize = 16.sp,
        fontWeight = FontWeight.Normal,
    )

    val statusTime: TextStyle @Composable get() = TextStyle(
        color = AnzhiTextPrimary,
        fontFamily = pixelFontFamily(),
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
    )

    val body: TextStyle = TextStyle(
        color = AnzhiTextPrimary,
        fontSize = 16.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 22.sp,
    )

    val bodySmall: TextStyle = TextStyle(
        color = AnzhiTextSecondary,
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 18.sp,
    )

    val label: TextStyle = TextStyle(
        color = AnzhiTextPrimary,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
    )

    val chatLabel: TextStyle @Composable get() = TextStyle(
        color = AnzhiTextTertiary,
        fontFamily = pixelFontFamily(),
        fontSize = 12.sp,
        fontWeight = FontWeight.Normal,
    )

    val chatBody: TextStyle = TextStyle(
        color = AnzhiTextPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.Normal,
        lineHeight = 21.sp,
    )

    val widgetTitle: TextStyle = TextStyle(
        color = AnzhiTextSecondary,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.3.sp,
    )

    val tempCardTitle: TextStyle = TextStyle(
        color = AnzhiTextPrimary,
        fontSize = 15.sp,
        fontWeight = FontWeight.Medium,
    )
}
