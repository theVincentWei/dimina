package com.didi.dimina.ui.container

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.ceil

/**
 * 导航栏标题(2026-11-29):单行显示;放得下原样静态,放不下按经典跑马灯节奏滚动——
 * 起点停一拍 → 匀速滚到尾 → 尾部停一拍 → 跳回起点 → 循环。
 * 文本宽度用 TextMeasurer 预测(不依赖布局回调,各端表现一致);
 * 滚动只吃溢出量,放得下时零动画。小程序侧照常传全名,容器自己决定静态/滚动。
 */
@Composable
fun MarqueeTitleText(text: String, color: Color, modifier: Modifier = Modifier) {
    val style = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.Bold, color = color)
    val textMeasurer = rememberTextMeasurer()
    var textWidthPx by remember(text) { mutableStateOf(0) }
    LaunchedEffect(text, color) {
        textWidthPx = textMeasurer.measure(
            text = AnnotatedString(text),
            style = style,
            maxLines = 1,
            softWrap = false,
            constraints = Constraints(),
        ).size.width
    }
    BoxWithConstraints(modifier = modifier.fillMaxWidth().clipToBounds()) {
        val slotPx = constraints.maxWidth
        val overflowPx = if (slotPx <= 0 || slotPx >= Constraints.Infinity) 0 else (textWidthPx - slotPx).coerceAtLeast(0)
        val offset = remember(text) { Animatable(0f) }
        val density = LocalDensity.current
        LaunchedEffect(text, textWidthPx, slotPx) {
            if (overflowPx <= 0) {
                offset.snapTo(0f)
                return@LaunchedEffect
            }
            val pxPerMs = with(density) { 30.dp.toPx() } / 1000f
            val scrollMs = ceil(overflowPx / pxPerMs).toLong().coerceIn(500L, 8000L)
            while (true) {
                delay(1200)
                offset.animateTo(overflowPx.toFloat(), tween(scrollMs.toInt(), easing = LinearEasing))
                delay(1500)
                offset.snapTo(0f)
            }
        }
        Text(
            text = text,
            style = style,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.graphicsLayer { translationX = -offset.value },
        )
    }
}
