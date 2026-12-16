package com.github.avbox.osc.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailFullScreenFrameTest {

    @Test
    fun fullBoxFollowsFullWhenNotRotating() {
        assertTrue(DetailFullScreenFrame.fullBox(rotating = false, fullScreen = true, landscapeNow = false))
        assertFalse(DetailFullScreenFrame.fullBox(rotating = false, fullScreen = false, landscapeNow = true))
    }

    @Test
    fun fullBoxFollowsLandscapeWhileRotating() {
        assertTrue(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = false, landscapeNow = true))
        assertFalse(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = false, landscapeNow = false))
    }

    @Test
    fun playerFullScreenFollowsFullWhenNotRotating() {
        assertTrue(DetailFullScreenFrame.playerFullScreen(rotating = false, fullScreen = true, landscapeNow = false))
        assertFalse(DetailFullScreenFrame.playerFullScreen(rotating = false, fullScreen = false, landscapeNow = true))
    }

    @Test
    fun playerFullScreenAlwaysFollowsFullScreenFlag() {
        // 2026-12-02 修复（5c5708b3）：旋转期间 playerFullScreen 也跟随 fullScreen 标志——
        // 旧实现（rotating 时返回 !landscapeNow）导致竖屏全屏被当成详情页小窗，
        // 控件点不出来、手势失效。现行为：任何时刻都返回 fullScreen。
        assertTrue(DetailFullScreenFrame.playerFullScreen(rotating = true, fullScreen = false, landscapeNow = false))
        assertTrue(DetailFullScreenFrame.playerFullScreen(rotating = true, fullScreen = false, landscapeNow = true))
        assertTrue(DetailFullScreenFrame.playerFullScreen(rotating = false, fullScreen = true, landscapeNow = false))
    }

    @Test
    fun fullBoxInvertsLandscapeWhileRotating() {
        // fullBox 在旋转期间跟随 landscapeNow（与 playerFullScreen 相反，两帧保持互补）
        assertTrue(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = false, landscapeNow = true))
        assertFalse(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = false, landscapeNow = false))
        assertTrue(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = true, landscapeNow = true))
        assertFalse(DetailFullScreenFrame.fullBox(rotating = true, fullScreen = true, landscapeNow = false))
    }
}
