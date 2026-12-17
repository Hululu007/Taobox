package com.github.avbox.osc.player

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PiPFloatManagerWiringTest {
    private val manager = source("app/src/main/java/com/github/avbox/osc/player/PiPFloatManager.kt")
    private val kernel = source("app/src/main/java/com/github/avbox/osc/player/PlayerKernelView.kt")
    private val texture = source("app/src/main/java/com/github/avbox/osc/player/host/EngineTextureRenderView.kt")
    private val detail = source("app/src/main/java/com/github/avbox/osc/ui/DetailActivity.kt")

    @Test
    fun sessionIsPublishedOnlyAfterWindowAddSucceeds() {
        val add = manager.indexOf("wm.addView(view, params)")
        val publish = manager.indexOf("session = newSession")
        assertTrue(add >= 0 && publish > add)
        assertTrue(manager.contains("restoreOriginalParent(hostView, originalParent, originalIndex, originalLayoutParams)"))
    }

    @Test
    fun surfaceViewCannotEnterUnsafeReparentPath() {
        assertTrue(manager.contains("hostView is SurfaceView"))
        assertTrue(manager.contains("hostView !is PlayerRenderView"))
    }

    @Test
    fun displayChangesUseRealDisplayAndReflow() {
        assertTrue(manager.contains("DisplayManager.DisplayListener"))
        assertTrue(manager.contains("maximumWindowMetrics"))
        assertTrue(manager.contains("FloatWindowGeometry.reflow"))
        assertFalse(manager.contains("showWhenStable"))
    }

    @Test
    fun gesturesUsePointerIdsAndPureStateMachine() {
        assertTrue(manager.contains("FloatGestureEngine"))
        assertTrue(manager.contains("event.getPointerId(index)"))
        assertTrue(manager.contains("Build.VERSION_CODES.Q"))
        assertTrue(manager.contains("gesture.pointerUp"))
    }

    @Test
    fun exitIsIdempotentAndCleansCallbacks() {
        assertTrue(manager.contains("if (closing) return"))
        assertTrue(manager.contains("removeViewImmediate"))
        assertTrue(manager.contains("displayReader?.unregister"))
        assertTrue(manager.contains("handler.removeCallbacksAndMessages(null)"))
        assertTrue(manager.contains("setListener(null)?.cancel()"))
    }

    @Test
    fun returningHostDoesNotReplaceHealthySurface() {
        val attach = kernel.substringAfter("fun pipAttachRenderView").substringBefore("override fun factoryRenderType")
        assertFalse(attach.contains("refreshSurface()"))
        assertTrue(attach.contains("pushRenderOutputResolution()"))
        val available = texture.substringAfter("override fun onSurfaceTextureAvailable")
            .substringBefore("private fun notifySurfaceReady")
        assertTrue(available.contains("currentSurface.isValid"))
        assertTrue(available.contains("mediaPlayer?.setSurface(currentSurface)"))
    }

    @Test
    fun closeAndDestroyRestorePipMode() {
        val close = detail.substringAfter("override fun onClose()").substringBefore("override fun onPictureInPictureModeChanged")
        assertTrue(close.contains("pipMode = false"))
        val destroy = detail.substringAfter("override fun onDestroy()")
        assertTrue(destroy.contains("container?.uiState()?.pipMode = false"))
        assertTrue(destroy.substringBefore("// 叉掉画中画兜底").contains("stopPlaybackForPipClosed()"))
    }

    @Test
    fun bufferingStillEntersPipOnHome() {
        val entry = detail.substringAfter("private fun tryEnterPip()").substringBefore("private fun enterPipFloat()")
        assertTrue(entry.contains("PlayState.BUFFERING"))
        assertTrue(entry.contains("state != com.github.avbox.osc.player.core.PlayState.PLAYING"))
    }

    @Test
    fun rootViewConsumesTapWhenTextureDoesNot() {
        assertTrue(manager.contains("isClickable = true"))
        assertTrue(manager.contains("override fun onTouchEvent"))
        assertTrue(manager.contains("gesture.up"))
    }

    @Test
    fun controlsHaveAccessibilityAndBoundaryState() {
        assertTrue(manager.contains("contentDescription"))
        assertTrue(manager.contains("hasPreviousEpisode()"))
        assertTrue(manager.contains("hasNextEpisode()"))
        assertTrue(detail.contains("override fun hasPreviousEpisode()"))
        assertTrue(detail.contains("override fun hasNextEpisode()"))
    }

    private fun source(path: String): String {
        val direct = File(path)
        if (direct.exists()) return direct.readText()
        return File("..", path).readText()
    }
}