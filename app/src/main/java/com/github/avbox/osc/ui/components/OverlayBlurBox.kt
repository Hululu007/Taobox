package com.github.avbox.osc.ui.components

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.unit.dp

private const val OverlayBlurRadiusDp = 22f

/**
 * 弹层背景模糊（上游 OverlayBlurBox 移植）：面板展开（panelCollapse→0）时背景渐模糊，
 * 收起（→1）时恢复清晰。API 31+ 支持 RenderEffect 模糊；视频在屏时由
 * OverlayBlurSuppression 抑制（防 SurfaceView Z-order 冲突）。
 */
@Composable
fun OverlayBlurBox(
    panelCollapse: State<Float>,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
        LocalOverlayBlurSuppression.current?.suppressed != true
    val radius = if (supported) {
        (OverlayBlurRadiusDp * (1f - panelCollapse.value).coerceIn(0f, 1f)).dp
    } else {
        0.dp
    }
    Box(modifier = modifier.fillMaxSize().blur(radius), content = content)
}