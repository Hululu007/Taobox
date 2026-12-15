package com.github.avbox.osc.player.host

import android.content.Context
import android.graphics.Bitmap
import android.view.View
import com.github.avbox.osc.player.core.KernelPlayer

interface PlayerRenderView {

    fun attachToPlayer(player: KernelPlayer)

    fun setVideoSize(videoWidth: Int, videoHeight: Int)

    fun setVideoRotation(degree: Int)

    fun setScaleType(scaleType: Int)

    /**
     * 临时覆盖缩放模式（悬浮小窗用）。
     *
     * 背景：小窗要求「铺满容器」，但内核在视频尺寸上报（onVideoSizeChanged）和 reparent 恢复时
     * 都会把缩放模式重置成宿主配置（等比适配），导致小窗里按 376×1920/1080=668.4 截断成 668px，
     * 少的那 1 像素露出卡片黑底 = 用户看到的黑线（右/下随机）。
     * 这里提供一个覆盖位：内核重置时若存在覆盖值就用覆盖值，小窗退出时清空即可恢复。
     */
    fun setOverrideScaleType(scaleType: Int?)

    fun getView(): View

    fun doScreenShot(): Bitmap?

    fun release()
}

abstract class PlayerRenderViewFactory {

    abstract fun createRenderView(context: Context): PlayerRenderView
}
