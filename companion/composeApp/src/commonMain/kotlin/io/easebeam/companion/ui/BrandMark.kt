package io.easebeam.companion.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 逸映品牌图标「光束投映」（与 tv/ 桌面图标与开屏几何一致：深墨蓝底、底部光点、向上展开的青蓝光锥）。
 */
@Composable
fun EaseBeamBrandMark(
    size: Dp = 28.dp,
    showBackground: Boolean = true,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        if (showBackground) {
            drawRoundRect(
                color = Color(0xFF000C39),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.24f, h * 0.24f),
            )
        }
        val dotCenter = Offset(w * 0.5f, h * 0.72f)
        val conePath = Path().apply {
            moveTo(dotCenter.x, dotCenter.y)
            lineTo(w * 0.24f, h * 0.16f)
            lineTo(w * 0.76f, h * 0.16f)
            close()
        }
        drawPath(
            path = conePath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    Color(0xFF38B6F0).copy(alpha = 0.92f),
                    Color(0xFF6DD0FF).copy(alpha = 0.35f),
                    Color(0xFFE8FAFF).copy(alpha = 0.95f),
                ),
                startY = h * 0.16f,
                endY = dotCenter.y,
            ),
        )
        drawCircle(
            color = Color(0xFF38B6F0).copy(alpha = 0.38f),
            radius = w * 0.14f,
            center = dotCenter,
        )
        drawCircle(
            color = Color(0xFFF2FBFF),
            radius = w * 0.068f,
            center = dotCenter,
        )
    }
}
