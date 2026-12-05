package com.github.avbox.osc.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * 视频 SurfaceView 与祖先层 RenderEffect（overlay 背景模糊）存在合成冲突：
 * 模糊开启时离屏合成会破坏 SurfaceView 的 Z-order，视频面盖住同层 Compose 内容。
 * 视频宿主在屏期间登记抑制模糊，宿主离场自动恢复。（上游 OverlayBlurSuppression 移植）
 */
@Stable
class OverlayBlurSuppressionState {
    private var holders by mutableIntStateOf(0)

    val suppressed: Boolean get() = holders > 0

    fun acquire() {
        holders++
    }

    fun release() {
        holders = (holders - 1).coerceAtLeast(0)
    }
}

val LocalOverlayBlurSuppression = staticCompositionLocalOf<OverlayBlurSuppressionState?> { null }

/** 视频播放区域调用：在屏期间抑制背景模糊，离场自动恢复。 */
@Composable
fun SuppressOverlayBlurWhileVisible(visible: Boolean) {
    val state = LocalOverlayBlurSuppression.current ?: return
    DisposableEffect(visible, state) {
        if (visible) state.acquire()
        onDispose { if (visible) state.release() }
    }
}

/** 上游 RegisterOverlayBlurSuppression：播放器组合期间登记抑制（视频不被弹层模糊） */
@Composable
fun RegisterOverlayBlurSuppression() {
    val suppression = LocalOverlayBlurSuppression.current ?: return
    DisposableEffect(suppression) {
        suppression.acquire()
        onDispose { suppression.release() }
    }
}