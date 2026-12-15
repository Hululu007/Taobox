package com.github.avbox.osc.player.host

import android.view.View

object RenderMeasure {

    const val SCALE_DEFAULT = 0
    const val SCALE_16_9 = 1
    const val SCALE_4_3 = 2
    const val SCALE_MATCH_PARENT = 3
    const val SCALE_ORIGINAL = 4
    const val SCALE_CENTER_CROP = 5

    /**
     * 按容器铺满（悬浮小窗用）：直接返回容器的像素尺寸（MeasureSpec.getSize），
     * 与 MATCH_PARENT 的区别是后者错误地返回了 MeasureSpec 原始整数（含模式位），
     * 会被上层解析成错误宽度导致右侧被切/留黑边。
     */
    const val SCALE_FILL_CONTAINER = 6

    fun measure(
        widthSpec: Int,
        heightSpec: Int,
        width: Int,
        height: Int,
        scaleType: Int,
        videoWidth: Int,
        videoHeight: Int,
        videoRotationDegree: Int,
    ): IntArray {
        var w = width
        var h = height
        if (videoRotationDegree == 90 || videoRotationDegree == 270) {
            val swapped = w
            w = h
            h = swapped
        }
        if (videoWidth == 0 || videoHeight == 0) {
            return intArrayOf(w, h)
        }
        when (scaleType) {
            SCALE_ORIGINAL -> {
                w = videoWidth
                h = videoHeight
            }
            SCALE_16_9 -> {
                if (h > w / 16 * 9) {
                    h = w / 16 * 9
                } else {
                    w = h / 9 * 16
                }
            }
            SCALE_4_3 -> {
                if (h > w / 4 * 3) {
                    h = w / 4 * 3
                } else {
                    w = h / 3 * 4
                }
            }
            SCALE_MATCH_PARENT -> {
                return if (videoRotationDegree == 90 || videoRotationDegree == 270) {
                    intArrayOf(heightSpec, widthSpec)
                } else {
                    intArrayOf(widthSpec, heightSpec)
                }
            }
            SCALE_FILL_CONTAINER -> {
                // 按容器铺满：返回容器真实像素尺寸（不是 MeasureSpec 原始整数）
                return if (videoRotationDegree == 90 || videoRotationDegree == 270) {
                    intArrayOf(View.MeasureSpec.getSize(heightSpec), View.MeasureSpec.getSize(widthSpec))
                } else {
                    intArrayOf(View.MeasureSpec.getSize(widthSpec), View.MeasureSpec.getSize(heightSpec))
                }
            }
            SCALE_CENTER_CROP -> {
                if (videoWidth * h > w * videoHeight) {
                    w = h * videoWidth / videoHeight
                } else {
                    h = w * videoHeight / videoWidth
                }
            }
            else -> {
                if (videoWidth * h < w * videoHeight) {
                    w = h * videoWidth / videoHeight
                } else if (videoWidth * h > w * videoHeight) {
                    h = w * videoHeight / videoWidth
                }
            }
        }
        return intArrayOf(w, h)
    }
}
