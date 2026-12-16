package com.github.avbox.osc.player.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class FloatWindowGeometryTest {
    private val portrait = ScreenBounds.ofSize(1080, 2400)
    private val landscape = ScreenBounds.ofSize(2400, 1080)

    @Test
    fun initialLandscapeVideo_usesRealAspectRatio() {
        val frame = FloatWindowGeometry.initialFrame(portrait, 3f, 1920, 1080)
        // Kotlin Float division rounds 1920f/1080f slightly above the exact rational value;
        // 670 / ratio therefore rounds to 376, and width is re-derived as 672. The invariant is
        // the sub-pixel aspect error, not a brittle integer produced by double-precision math.
        assertTrue(abs(frame.width.toFloat() / frame.height - 16f / 9f) < 0.01f)
        assertTrue(frame.width in 668..672)
        assertTrue(frame.x >= 0 && frame.right <= portrait.right)
        assertTrue(frame.y >= 0 && frame.bottom <= portrait.bottom)
    }

    @Test
    fun initialPortraitVideo_fitsHeightWithoutCroppingWindow() {
        val frame = FloatWindowGeometry.initialFrame(portrait, 3f, 1080, 1920)
        assertTrue(frame.height <= (portrait.height * 0.78f).toInt())
        assertTrue(abs(frame.width.toFloat() / frame.height - 0.5625f) < 0.01f)
    }

    @Test
    fun unknownVideoSize_usesSixteenNineFallback() {
        val frame = FloatWindowGeometry.initialFrame(portrait, 3f, 0, 0)
        assertTrue(abs(frame.width.toFloat() / frame.height - 16f / 9f) < 0.01f)
    }

    @Test
    fun extremeAspectRatio_isBoundedByBothAxes() {
        val ultraWide = FloatWindowGeometry.initialFrame(portrait, 3f, 10000, 1)
        assertTrue(ultraWide.width <= portrait.width)
        assertTrue(ultraWide.height >= 1)
        val ultraTall = FloatWindowGeometry.initialFrame(portrait, 3f, 1, 10000)
        assertTrue(ultraTall.height <= (portrait.height * 0.78f).toInt())
        assertTrue(ultraTall.width >= 1)
    }

    @Test
    fun clampPosition_neverLeavesDisplay() {
        val frame = WindowFrame(-500, 9000, 600, 338)
        val clamped = FloatWindowGeometry.clampPosition(frame, portrait)
        assertEquals(0, clamped.x)
        assertEquals(portrait.bottom - frame.height, clamped.y)
    }

    @Test
    fun reflowRotation_preservesRelativeCenterAndFits() {
        val old = WindowFrame(100, 1600, 669, 376)
        val next = FloatWindowGeometry.reflow(old, portrait, landscape, 3f)
        assertTrue(next.right <= landscape.right)
        assertTrue(next.bottom <= landscape.bottom)
        assertTrue(abs(next.centerX() / landscape.width - old.centerX() / portrait.width) < 0.02f)
        assertTrue(abs(next.centerY() / landscape.height - old.centerY() / portrait.height) < 0.03f)
    }

    @Test
    fun sizeLimits_followDensityInsteadOfHardcodedPixels() {
        val phone = FloatWindowGeometry.sizeLimits(portrait, 3f, 16f / 9f)
        val tablet = FloatWindowGeometry.sizeLimits(ScreenBounds.ofSize(1600, 2560), 2f, 16f / 9f)
        assertTrue(tablet.maxWidth > phone.maxWidth)
        assertTrue(phone.minWidth >= 224 * 3)
    }

    @Test
    fun narrowSplitScreen_physicalWidthWinsOverDpMinimum() {
        val narrow = ScreenBounds.ofSize(200, 800)
        val frame = FloatWindowGeometry.initialFrame(narrow, 3f, 1920, 1080)
        assertTrue(frame.width <= narrow.width)
        assertTrue(frame.right <= narrow.right)
        assertTrue(frame.height <= narrow.height)
    }

    @Test
    fun drag_usesPointerIdAfterIndexChanges() {
        val harness = GestureHarness()
        harness.engine.down(p(7, 100f, 100f), harness.frame)
        harness.engine.secondDown(p(7, 100f, 100f), p(9, 200f, 100f), harness.frame)
        // Pointer 7 lifts; index 0 now belongs to pointer 9.
        harness.engine.pointerUp(7, p(9, 220f, 120f))
        harness.engine.move(listOf(p(9, 230f, 130f)))
        assertEquals(harness.startX + 10, harness.frame.x)
        assertEquals(harness.startY + 10, harness.frame.y)
    }

    @Test
    fun pinchToSingleFinger_doesNotJump() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.secondDown(p(1, 100f, 100f), p(2, 200f, 100f), harness.frame)
        harness.engine.move(listOf(p(1, 80f, 100f), p(2, 240f, 100f)))
        val before = harness.frame
        harness.engine.pointerUp(1, p(2, 240f, 100f))
        harness.engine.move(listOf(p(2, 240f, 100f)))
        assertEquals(before, harness.frame)
    }

    @Test
    fun pinchTranslation_movesAnchorWithFingers() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.secondDown(p(1, 100f, 100f), p(2, 200f, 100f), harness.frame)
        harness.engine.move(listOf(p(1, 130f, 120f), p(2, 230f, 120f)))
        assertEquals(harness.startX + 30, harness.frame.x)
        assertEquals(harness.startY + 20, harness.frame.y)
        assertEquals(harness.startWidth, harness.frame.width)
    }

    @Test
    fun pinchAtMaximum_doesNotDrift() {
        val harness = GestureHarness(width = 1000, height = 562)
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.secondDown(p(1, 100f, 100f), p(2, 200f, 100f), harness.frame)
        harness.engine.move(listOf(p(1, 0f, 100f), p(2, 500f, 100f)))
        val first = harness.frame
        harness.engine.move(listOf(p(1, -100f, 100f), p(2, 700f, 100f)))
        assertEquals(first, harness.frame)
    }

    @Test
    fun dragAtEdge_doesNotAccumulateHiddenOffset() {
        val harness = GestureHarness(x = 0, y = 100)
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.move(listOf(p(1, 0f, 100f)))
        assertEquals(0, harness.frame.x)
        harness.engine.move(listOf(p(1, 10f, 100f)))
        assertEquals(10, harness.frame.x)
    }

    @Test
    fun parentInterceptRebase_doesNotApplySlopAsJump() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.rebaseDrag(p(1, 120f, 100f))
        harness.engine.move(listOf(p(1, 125f, 100f)))
        assertEquals(harness.startX + 5, harness.frame.x)
    }

    @Test
    fun tapOnlyFiresForUnmovedPrimaryPointer() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.up(1, movedBeyondSlop = false)
        assertEquals(1, harness.taps)
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.up(1, movedBeyondSlop = true)
        assertEquals(1, harness.taps)
    }

    @Test
    fun cancelNeverEmitsTapOrStalePinch() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.cancel()
        harness.engine.up(1, movedBeyondSlop = false)
        assertEquals(0, harness.taps)
        assertFalse(harness.engine.mode == FloatGestureEngine.Mode.PINCH)
    }

    @Test
    fun coincidentPointersDoNotDivideByZero() {
        val harness = GestureHarness()
        harness.engine.down(p(1, 100f, 100f), harness.frame)
        harness.engine.secondDown(p(1, 100f, 100f), p(2, 100f, 100f), harness.frame)
        harness.engine.move(listOf(p(1, 100f, 100f), p(2, 100f, 100f)))
        assertEquals(harness.startWidth, harness.frame.width)
    }

    private fun p(id: Int, x: Float, y: Float) = FloatWindowGeometry.Pointer(id, x, y)

    private class GestureHarness(
        x: Int = 100,
        y: Int = 200,
        width: Int = 500,
        height: Int = 281,
    ) {
        val startX = x
        val startY = y
        val startWidth = width
        var frame = WindowFrame(x, y, width, height)
        var taps = 0
        val engine = FloatGestureEngine(
            applyFrame = { frame = it },
            onTap = { taps++ },
        ).also { it.reset(frame, ScreenBounds.ofSize(1080, 2400), 3f) }
    }
}