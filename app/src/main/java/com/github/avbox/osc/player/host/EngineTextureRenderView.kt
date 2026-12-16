package com.github.avbox.osc.player.host

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.View
import com.github.avbox.osc.player.core.KernelPlayer
import com.github.avbox.osc.util.AppLog

@SuppressLint("ViewConstructor")
class EngineTextureRenderView(
    context: Context,
) : TextureView(context), PlayerRenderView, TextureView.SurfaceTextureListener, TextureRenderHost {

    private var mediaPlayer: KernelPlayer? = null

    private var texture: SurfaceTexture? = null

    private var surface: Surface? = null

    private var retiredSurface: Surface? = null

    private var surfaceReadyListener: Runnable? = null

    private var outputWidth = 0

    private var outputHeight = 0

    private var scaleType = RenderMeasure.SCALE_DEFAULT

    /** 临时覆盖的缩放模式（小窗铺满用）；非空时内核的重置不生效。 */
    private var overrideScaleType: Int? = null

    private var videoWidth = 0

    private var videoHeight = 0

    private var videoRotationDegree = 0

    init {
        surfaceTextureListener = this
        AppLog.i("echo-render-view: create TextureView")
    }

    override fun setOnSurfaceReadyListener(listener: Runnable?) {
        surfaceReadyListener = listener
    }

    override fun setOutputSize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        if (width == outputWidth && height == outputHeight) return
        outputWidth = width
        outputHeight = height
        applyOutputBufferSize()
        refreshSurface()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 视图尺寸变化时【不】把缓冲改成视图尺寸：缓冲必须保持视频原生尺寸
        // （如 1920x1080），TextureView 才会把整帧按比例缩放到视图里；
        // 改成视图尺寸 = 按小缓冲渲染 → 画面裁切/露黑边（diag.log 实锤）。
        // 这里只补一次原生缓冲尺寸（幂等、不换面），避免 TextureView 建层后把 buffer 改小。
        applyOutputBufferSize()
    }

    private fun applyOutputBufferSize() {
        val surfaceTexture = texture ?: return
        if (outputWidth <= 0 || outputHeight <= 0) return
        surfaceTexture.setDefaultBufferSize(outputWidth, outputHeight)
        com.github.avbox.osc.util.DiagLog.i("KERNEL", "bufferSize ${outputWidth}x$outputHeight view=${width}x$height")
    }

    override fun refreshSurface(): Boolean {
        val surfaceTexture = texture ?: return false
        val player = mediaPlayer ?: return false
        releaseRetiredSurface()
        retiredSurface = surface
        val newSurface = Surface(surfaceTexture)
        surface = newSurface
        player.setSurface(newSurface)
        notifySurfaceReady()
        return true
    }

    private fun releaseRetiredSurface() {
        retiredSurface?.release()
        retiredSurface = null
    }

    override fun attachToPlayer(player: KernelPlayer) {
        mediaPlayer = player
        val current = surface
        if (current != null) {
            player.setSurface(current)
            notifySurfaceReady()
        }
    }

    override fun setVideoSize(videoWidth: Int, videoHeight: Int) {
        if (videoWidth > 0 && videoHeight > 0) {
            this.videoWidth = videoWidth
            this.videoHeight = videoHeight
            requestLayout()
        }
    }

    override fun setVideoRotation(degree: Int) {
        videoRotationDegree = degree
        rotation = degree.toFloat()
    }

    override fun setScaleType(scaleType: Int) {
        // 有临时覆盖（小窗铺满模式）时忽略外部重置：内核在视频尺寸上报/reparent 恢复时
        // 会按宿主配置重置缩放模式，等比适配会把 376×1920/1080=668.4 截成 668px，
        // 少的 1 像素露出卡片黑底 = 用户看到的黑线。
        if (overrideScaleType != null) return
        this.scaleType = scaleType
        requestLayout()
    }

    override fun setOverrideScaleType(scaleType: Int?) {
        overrideScaleType = scaleType
        if (scaleType != null) {
            this.scaleType = scaleType
            requestLayout()
        }
    }

    override fun getView(): View = this

    override fun doScreenShot(): Bitmap? = bitmap

    override fun release() {
        mediaPlayer?.detachVideoSurface()
        mediaPlayer = null
        releaseRetiredSurface()
        surface?.release()
        surface = null
        texture?.release()
        texture = null
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val measured = RenderMeasure.measure(
            widthMeasureSpec,
            heightMeasureSpec,
            View.MeasureSpec.getSize(widthMeasureSpec),
            View.MeasureSpec.getSize(heightMeasureSpec),
            scaleType,
            videoWidth,
            videoHeight,
            videoRotationDegree,
        )
        setMeasuredDimension(measured[0], measured[1])
    }

    override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
        val existing = texture
        if (existing != null) {
            setSurfaceTexture(existing)
            // Reparenting recreates the hardware layer, not the SurfaceTexture. Restore the native
            // decoder buffer and keep the existing Surface binding; replacing the wrapper here is
            // an unnecessary output-surface switch and causes a visible flash/stall.
            applyOutputBufferSize()
            val currentSurface = surface
            if (currentSurface != null && currentSurface.isValid) {
                mediaPlayer?.setSurface(currentSurface)
                notifySurfaceReady()
            } else {
                refreshSurface()
            }
            return
        }
        texture = surfaceTexture
        surface = Surface(surfaceTexture)
        applyOutputBufferSize()
        val player = mediaPlayer
        if (player != null) {
            player.setSurface(surface)
            notifySurfaceReady()
        }
    }

    private fun notifySurfaceReady() {
        surfaceReadyListener?.run()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        // 视图尺寸变化（reparent/缩放）后，缓冲必须仍是视频原生尺寸：
        // 重新推一次原始输出分辨率（幂等，不换面），避免 TextureView 把 buffer 改成视图尺寸。
        applyOutputBufferSize()
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = false

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        // 不在每帧写 buffer：setDefaultBufferSize 每帧调用会触发缓冲重配 + 额外拷贝，
        // 缩放小窗时就是抖动来源（diag.log 里 bufferSize 刷屏的根因）。
        // 缓冲尺寸在「视图尺寸回调」和「建层/换面」时各补一次即可。
    }
}
