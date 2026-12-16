package com.github.avbox.osc.player.pip

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Immutable window rectangle in physical screen pixels. */
data class WindowFrame(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
) {
    val right: Int get() = x + width
    val bottom: Int get() = y + height

    fun centerX(): Float = x + width / 2f
    fun centerY(): Float = y + height / 2f
}

/** Physical display bounds; origin is normally zero but kept explicit for multi-window devices. */
data class ScreenBounds(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = max(1, right - left)
    val height: Int get() = max(1, bottom - top)

    companion object {
        fun ofSize(width: Int, height: Int): ScreenBounds =
            ScreenBounds(right = max(1, width), bottom = max(1, height))
    }
}

/**
 * Pure geometry policy for the floating player. No Android types are used here so every edge case
 * can be exercised by fast JVM tests on all supported API levels.
 */
object FloatWindowGeometry {
    const val DEFAULT_ASPECT_RATIO = 16f / 9f
    private const val MIN_WIDTH_DP = 224f
    private const val MAX_WIDTH_FRACTION = 0.94f
    private const val MAX_HEIGHT_FRACTION = 0.78f
    private const val INITIAL_WIDTH_FRACTION = 0.62f

    fun aspectRatio(videoWidth: Int, videoHeight: Int): Float =
        if (videoWidth > 0 && videoHeight > 0) {
            videoWidth.toFloat() / videoHeight
        } else {
            DEFAULT_ASPECT_RATIO
        }

    /** Width/height limits derived from the current display and density, never hard-coded pixels. */
    fun sizeLimits(screen: ScreenBounds, density: Float, aspectRatio: Float): SizeLimits {
        val safeDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val ratio = normalizedRatio(aspectRatio)
        val preferredMinWidth = max(1, (MIN_WIDTH_DP * safeDensity).roundToInt())
        val maxWidth = max(1, min((screen.width * MAX_WIDTH_FRACTION).roundToInt(), screen.width))
        // On a narrow split-screen display the physical width wins over the dp preference.
        val minWidth = min(preferredMinWidth, maxWidth)
        // Floor the physical cap: rounding 0.78 * height upward can otherwise produce a frame one
        // pixel taller than the policy allows (and than callers reasonably assert).
        val maxHeight = max(1, min((screen.height * MAX_HEIGHT_FRACTION).toInt(), screen.height))
        return SizeLimits(minWidth, maxWidth, maxHeight, ratio)
    }

    fun initialFrame(
        screen: ScreenBounds,
        density: Float,
        videoWidth: Int,
        videoHeight: Int,
    ): WindowFrame {
        val ratio = aspectRatio(videoWidth, videoHeight)
        val limits = sizeLimits(screen, density, ratio)
        val desiredWidth = (minOf(screen.width, screen.height) * INITIAL_WIDTH_FRACTION).roundToInt()
        val size = fitSize(desiredWidth, (desiredWidth / ratio).roundToInt(), limits)
        return clampPosition(
            WindowFrame(
                x = screen.left + ((screen.width - size.width) / 2f).roundToInt(),
                y = screen.top + (screen.height * 0.64f - size.height / 2f).roundToInt(),
                width = size.width,
                height = size.height,
            ),
            screen,
        )
    }

    fun clampPosition(frame: WindowFrame, screen: ScreenBounds): WindowFrame {
        val maxX = max(screen.left, screen.right - frame.width)
        val maxY = max(screen.top, screen.bottom - frame.height)
        return frame.copy(
            x = frame.x.coerceIn(screen.left, maxX),
            y = frame.y.coerceIn(screen.top, maxY),
        )
    }

    /** Fit a requested size while preserving its aspect ratio as closely as integer pixels allow. */
    fun fitSize(width: Int, height: Int, limits: SizeLimits): Size {
        val requestedWidth = max(1, width)
        val requestedHeight = max(1, height)
        val ratio = if (requestedHeight > 0) requestedWidth.toFloat() / requestedHeight else limits.aspectRatio
        var w = requestedWidth.coerceIn(limits.minWidth, limits.maxWidth)
        var h = max(1, (w / ratio).roundToInt())
        if (h > limits.maxHeight) {
            h = limits.maxHeight
            val widthAtMaxHeight = max(1, (h * ratio).roundToInt())
            w = widthAtMaxHeight.coerceIn(limits.minWidth, limits.maxWidth)
            // If the minimum width forces a tall ratio beyond the height cap, the physical screen
            // constraint wins over preserving an extreme aspect ratio. Never return an offscreen
            // frame merely to satisfy a dp preference or a pathological video ratio.
            h = if (widthAtMaxHeight < limits.minWidth) {
                limits.maxHeight
            } else {
                max(1, (w / ratio).roundToInt()).coerceAtMost(limits.maxHeight)
            }
        }
        return Size(w, max(1, h))
    }

    /**
     * Refit after rotation without losing the user's relative placement or zoom. The old center is
     * mapped proportionally into the new display, then clamped using the final size.
     */
    fun reflow(old: WindowFrame, oldScreen: ScreenBounds, newScreen: ScreenBounds, density: Float): WindowFrame {
        val ratio = old.width.toFloat() / max(1, old.height)
        val limits = sizeLimits(newScreen, density, ratio)
        val oldFraction = old.width.toFloat() / max(1, min(oldScreen.width, oldScreen.height))
        val targetWidth = (min(newScreen.width, newScreen.height) * oldFraction).roundToInt()
        val size = fitSize(targetWidth, (targetWidth / ratio).roundToInt(), limits)
        val fx = ((old.centerX() - oldScreen.left) / oldScreen.width).coerceIn(0f, 1f)
        val fy = ((old.centerY() - oldScreen.top) / oldScreen.height).coerceIn(0f, 1f)
        return clampPosition(
            WindowFrame(
                x = newScreen.left + (fx * newScreen.width - size.width / 2f).roundToInt(),
                y = newScreen.top + (fy * newScreen.height - size.height / 2f).roundToInt(),
                width = size.width,
                height = size.height,
            ),
            newScreen,
        )
    }

    fun distance(a: Pointer, b: Pointer): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }

    fun midpoint(a: Pointer, b: Pointer): PointF = PointF((a.x + b.x) / 2f, (a.y + b.y) / 2f)

    fun normalizedRatio(value: Float): Float =
        if (value.isFinite() && value > 0f) value.coerceIn(0.2f, 5f) else DEFAULT_ASPECT_RATIO

    data class Size(val width: Int, val height: Int)

    data class SizeLimits(
        val minWidth: Int,
        val maxWidth: Int,
        val maxHeight: Int,
        val aspectRatio: Float,
    )

    data class Pointer(val id: Int, val x: Float, val y: Float)
    data class PointF(val x: Float, val y: Float)
}

/**
 * Pointer-id based drag/pinch state machine. Coordinates supplied to this class must already be in
 * one stable coordinate space (raw screen coordinates). It deliberately knows nothing about
 * MotionEvent indices, which change whenever a pointer is lifted.
 */
class FloatGestureEngine(
    private val applyFrame: (WindowFrame) -> Unit,
    private val onTap: () -> Unit,
) {
    enum class Mode { IDLE, DRAG, PINCH }

    var mode: Mode = Mode.IDLE
        private set

    private var frame = WindowFrame(0, 0, 1, 1)
    private var screen = ScreenBounds.ofSize(1, 1)
    private var density = 1f
    private var primaryId = INVALID_ID
    private var secondaryId = INVALID_ID
    private var lastPrimary = FloatWindowGeometry.PointF(0f, 0f)
    private var pinchStartDistance = 0f
    private var pinchStartMid = FloatWindowGeometry.PointF(0f, 0f)
    private var pinchStartFrame = frame
    private var anchorX = 0.5f
    private var anchorY = 0.5f

    fun reset(window: WindowFrame, display: ScreenBounds, displayDensity: Float) {
        frame = window
        screen = display
        density = displayDensity
        cancel()
    }

    fun updateDisplay(display: ScreenBounds, displayDensity: Float, window: WindowFrame) {
        screen = display
        density = displayDensity
        frame = window
        // A configuration change invalidates absolute-coordinate baselines.
        cancel()
    }

    fun down(pointer: FloatWindowGeometry.Pointer, window: WindowFrame) {
        frame = window
        primaryId = pointer.id
        secondaryId = INVALID_ID
        lastPrimary = FloatWindowGeometry.PointF(pointer.x, pointer.y)
        mode = Mode.DRAG
    }

    fun secondDown(
        first: FloatWindowGeometry.Pointer,
        second: FloatWindowGeometry.Pointer,
        window: WindowFrame,
    ) {
        frame = window
        primaryId = first.id
        secondaryId = second.id
        beginPinch(first, second)
    }

    /** Rebase when a parent intercepts an in-progress child gesture at the touch-slop boundary. */
    fun rebaseDrag(pointer: FloatWindowGeometry.Pointer) {
        if (mode == Mode.DRAG && pointer.id == primaryId) {
            lastPrimary = FloatWindowGeometry.PointF(pointer.x, pointer.y)
        }
    }

    fun move(pointers: List<FloatWindowGeometry.Pointer>) {
        when (mode) {
            Mode.IDLE -> Unit
            Mode.DRAG -> {
                val p = pointers.firstOrNull { it.id == primaryId } ?: return
                val dx = p.x - lastPrimary.x
                val dy = p.y - lastPrimary.y
                if (abs(dx) < 0.5f && abs(dy) < 0.5f) return
                val next = FloatWindowGeometry.clampPosition(
                    frame.copy(x = frame.x + dx.roundToInt(), y = frame.y + dy.roundToInt()),
                    screen,
                )
                val previous = frame
                commit(next)
                // Rebase from the actually applied delta so hitting an edge cannot accumulate a
                // hidden offset that later makes the window jump in the opposite direction.
                lastPrimary = FloatWindowGeometry.PointF(
                    p.x - (next.x - previous.x),
                    p.y - (next.y - previous.y),
                )
            }
            Mode.PINCH -> {
                val first = pointers.firstOrNull { it.id == primaryId } ?: return
                val second = pointers.firstOrNull { it.id == secondaryId } ?: return
                val startDistance = pinchStartDistance
                if (startDistance <= 1f) return
                val distance = FloatWindowGeometry.distance(first, second)
                if (distance <= 1f) return
                val mid = FloatWindowGeometry.midpoint(first, second)
                val scale = distance / startDistance
                val limits = FloatWindowGeometry.sizeLimits(
                    screen,
                    density,
                    pinchStartFrame.width.toFloat() / max(1, pinchStartFrame.height),
                )
                val size = FloatWindowGeometry.fitSize(
                    (pinchStartFrame.width * scale).roundToInt(),
                    (pinchStartFrame.height * scale).roundToInt(),
                    limits,
                )
                // A pure two-finger translation must remain a translation even when the starting
                // window is below the current minimum (e.g. after moving to a denser display).
                // Do not let fitSize silently enlarge it and shift the anchor by half that delta.
                val finalSize = if (abs(scale - 1f) < 0.001f) {
                    FloatWindowGeometry.Size(pinchStartFrame.width, pinchStartFrame.height)
                } else {
                    size
                }
                val x = pinchStartFrame.x + (mid.x - pinchStartMid.x) -
                    (finalSize.width - pinchStartFrame.width) * anchorX
                val y = pinchStartFrame.y + (mid.y - pinchStartMid.y) -
                    (finalSize.height - pinchStartFrame.height) * anchorY
                val next = FloatWindowGeometry.clampPosition(
                    WindowFrame(x.roundToInt(), y.roundToInt(), finalSize.width, finalSize.height),
                    screen,
                )
                commit(next)
            }
        }
    }

    /** One of two pinch pointers lifted: continue dragging with the surviving pointer, no jump. */
    fun pointerUp(liftedId: Int, remaining: FloatWindowGeometry.Pointer?) {
        if (mode == Mode.PINCH && (liftedId == primaryId || liftedId == secondaryId) && remaining != null) {
            primaryId = remaining.id
            secondaryId = INVALID_ID
            lastPrimary = FloatWindowGeometry.PointF(remaining.x, remaining.y)
            mode = Mode.DRAG
        } else if (liftedId == primaryId) {
            cancel()
        }
    }

    fun up(liftedId: Int, movedBeyondSlop: Boolean) {
        val tap = mode == Mode.DRAG && liftedId == primaryId && !movedBeyondSlop
        cancel()
        if (tap) onTap()
    }

    fun cancel() {
        mode = Mode.IDLE
        primaryId = INVALID_ID
        secondaryId = INVALID_ID
        pinchStartDistance = 0f
    }

    private fun beginPinch(first: FloatWindowGeometry.Pointer, second: FloatWindowGeometry.Pointer) {
        pinchStartDistance = FloatWindowGeometry.distance(first, second)
        if (pinchStartDistance <= 1f) {
            mode = Mode.DRAG
            primaryId = first.id
            lastPrimary = FloatWindowGeometry.PointF(first.x, first.y)
            return
        }
        pinchStartMid = FloatWindowGeometry.midpoint(first, second)
        pinchStartFrame = frame
        anchorX = ((pinchStartMid.x - frame.x) / max(1, frame.width)).coerceIn(0f, 1f)
        anchorY = ((pinchStartMid.y - frame.y) / max(1, frame.height)).coerceIn(0f, 1f)
        mode = Mode.PINCH
    }

    private fun commit(next: WindowFrame) {
        if (next == frame) return
        frame = next
        applyFrame(next)
    }

    companion object {
        const val INVALID_ID = -1
    }
}