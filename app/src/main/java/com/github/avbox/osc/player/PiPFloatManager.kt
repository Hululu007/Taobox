package com.github.avbox.osc.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.MainThread
import com.github.avbox.osc.R
import com.github.avbox.osc.player.host.PlayerRenderView
import com.github.avbox.osc.player.host.RenderMeasure
import com.github.avbox.osc.player.pip.FloatGestureEngine
import com.github.avbox.osc.player.pip.FloatWindowGeometry
import com.github.avbox.osc.player.pip.ScreenBounds
import com.github.avbox.osc.player.pip.WindowFrame
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.DiagLog
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating player window built around a TextureView reparent.
 *
 * The manager owns exactly one session. A session is created only after WindowManager.addView
 * succeeds, so permission failures are synchronous and the host can immediately restore its view.
 * Geometry and pointer-id handling live in pure Kotlin classes under player/pip and are unit-tested.
 */
object PiPFloatManager {
    internal class Session(
        val windowManager: WindowManager,
        val view: FloatWindowView,
        val params: WindowManager.LayoutParams,
        val listener: OnPiPActionListener,
        val hostScaleType: Int?,
        var frame: WindowFrame,
        var screen: ScreenBounds,
    )

    private var session: Session? = null
    private var closing = false

    /** Kept for source compatibility; assigning null closes the active session. */
    var listener: OnPiPActionListener?
        get() = session?.listener
        set(value) {
            // A listener belongs to a session. Never retain an Activity without an attached window.
            if (value == null && session?.listener != null) closeInternal(null)
        }

    val isShowing: Boolean get() = session != null

    @MainThread
    fun updatePosition(x: Int, y: Int) {
        val s = session ?: return
        applyFrame(s, FloatWindowGeometry.clampPosition(s.frame.copy(x = x, y = y), s.screen))
    }

    @MainThread
    fun updateSize(width: Int, height: Int) {
        val s = session ?: return
        val limits = FloatWindowGeometry.sizeLimits(
            s.screen,
            s.view.resources.displayMetrics.density,
            s.frame.width.toFloat() / s.frame.height.coerceAtLeast(1),
        )
        val size = FloatWindowGeometry.fitSize(width, height, limits)
        applyFrame(s, FloatWindowGeometry.clampPosition(
            s.frame.copy(width = size.width, height = size.height), s.screen,
        ))
    }

    @MainThread
    fun updateWindow(width: Int, height: Int, x: Int, y: Int) {
        val s = session ?: return
        applyFrame(s, FloatWindowGeometry.clampPosition(WindowFrame(x, y, width, height), s.screen))
    }

    fun cardOrigin(): Point? = session?.frame?.let { Point(it.x, it.y) }

    fun hostScaleTypeSnapshot(): Int? = session?.hostScaleType

    fun layoutParamsCopy(): WindowManager.LayoutParams? = session?.params?.let { src ->
        WindowManager.LayoutParams().also { dst ->
            dst.copyFrom(src)
        }
    }

    @MainThread
    fun syncPauseIcon(isPaused: Boolean) {
        session?.view?.syncPauseIcon(isPaused)
    }

    /**
     * Attach [hostView] to a new overlay synchronously. Only TextureView can cross window trees
     * without destroying its surface; SurfaceView callers fall back to system PiP instead.
     */
    @MainThread
    fun show(
        context: Context,
        hostView: View,
        videoW: Int,
        videoH: Int,
        listener: OnPiPActionListener,
        hostScaleType: Int? = null,
        onFailed: ((View) -> Unit)? = null,
    ): Boolean {
        checkMainThread()
        if (session != null) return true
        if (closing) return false
        if (hostView is SurfaceView || hostView !is PlayerRenderView) {
            DiagLog.i("PIP", "float rejected: render view cannot be reparented safely")
            return false
        }
        val appContext = context.applicationContext
        val wm = appContext.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return false
        val displayReader = DisplayReader(appContext)
        val screen = displayReader.bounds()
        val density = appContext.resources.displayMetrics.density
        val frame = FloatWindowGeometry.initialFrame(screen, density, videoW, videoH)
        val view = FloatWindowView(appContext, listener, hostScaleType)
        val originalParent = hostView.parent as? ViewGroup
        val originalIndex = originalParent?.indexOfChild(hostView) ?: -1
        val originalLayoutParams = hostView.layoutParams

        // Detach only for the atomic addView attempt. Every failure path restores the exact slot.
        originalParent?.removeView(hostView)
        view.setRenderView(hostView)
        val params = createLayoutParams(frame)
        try {
            wm.addView(view, params)
        } catch (error: Throwable) {
            AppLog.e("PiPFloat", error)
            DiagLog.e("PIP", "float denied: ${error.message}")
            view.detachRenderView()
            restoreOriginalParent(hostView, originalParent, originalIndex, originalLayoutParams)
                ?: onFailed?.invoke(hostView)
            return false
        }

        val newSession = Session(wm, view, params, listener, hostScaleType, frame, screen)
        session = newSession
        view.bind(newSession, displayReader)
        view.playEnterAnimation()
        DiagLog.i("PIP", "float shown ${frame.width}x${frame.height} screen=${screen.width}x${screen.height}")
        return true
    }

    @MainThread
    fun hide(onDetached: (View) -> Unit) {
        checkMainThread()
        closeInternal(onDetached)
    }

    @MainThread
    fun hideWithExpandAnimation(onDetached: (View) -> Unit) {
        checkMainThread()
        val s = session ?: return
        if (closing) return
        closing = true
        s.view.prepareForExit()
        s.view.playExpandAnimation(s.screen) { closeInternal(onDetached) }
    }

    private fun closeInternal(onDetached: ((View) -> Unit)?) {
        val s = session ?: run {
            closing = false
            return
        }
        // Publish terminal state before callbacks: lifecycle callbacks may re-enter hide().
        session = null
        closing = false
        s.view.unbind()
        val host = s.view.detachRenderView()
        try {
            s.windowManager.removeViewImmediate(s.view)
        } catch (error: Throwable) {
            AppLog.e("PiPFloat", error)
        }
        DiagLog.i("PIP", "float hidden")
        if (host != null) onDetached?.invoke(host)
    }

    private fun applyFrame(s: Session, requested: WindowFrame) {
        if (closing || session !== s || requested == s.frame) return
        s.frame = requested
        s.params.width = requested.width
        s.params.height = requested.height
        s.params.x = requested.x
        s.params.y = requested.y
        try {
            s.windowManager.updateViewLayout(s.view, s.params)
        } catch (error: Throwable) {
            AppLog.e("PiPFloat", error)
            closeInternal(null)
        }
    }

    private fun onDisplayChanged(s: Session, reader: DisplayReader) {
        if (session !== s || closing) return
        val nextScreen = reader.bounds()
        if (nextScreen == s.screen) return
        val next = FloatWindowGeometry.reflow(
            s.frame,
            s.screen,
            nextScreen,
            s.view.resources.displayMetrics.density,
        )
        s.screen = nextScreen
        s.view.onDisplayChanged(nextScreen, next)
        applyFrame(s, next)
        DiagLog.i("PIP", "float reflow ${next.width}x${next.height}@${next.x},${next.y}")
    }

    private fun createLayoutParams(frame: WindowFrame): WindowManager.LayoutParams =
        WindowManager.LayoutParams().apply {
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
            }
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            format = PixelFormat.RGBA_8888
            gravity = Gravity.TOP or Gravity.START
            width = frame.width
            height = frame.height
            x = frame.x
            y = frame.y
        }

    private fun restoreOriginalParent(
        view: View,
        parent: ViewGroup?,
        index: Int,
        layoutParams: ViewGroup.LayoutParams?,
    ): Boolean {
        if (parent == null) return false
        return try {
            val safeIndex = if (index >= 0) index.coerceAtMost(parent.childCount) else parent.childCount
            parent.addView(view, safeIndex, layoutParams)
            true
        } catch (error: Throwable) {
            AppLog.e("PiPFloat", error)
            false
        }
    }

    private fun checkMainThread() {
        check(Looper.myLooper() == Looper.getMainLooper()) { "PiPFloatManager must be used on the main thread" }
    }

    /** Reads the real default display, never the stopped Activity's frozen resources. */
    internal class DisplayReader(context: Context) {
        private val appContext = context.applicationContext
        private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager

        fun bounds(): ScreenBounds {
            val display = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val metrics = appContext.getSystemService(WindowManager::class.java)
                        ?.maximumWindowMetrics
                    val rect = metrics?.bounds
                    if (rect != null && rect.width() > 0 && rect.height() > 0) {
                        return ScreenBounds(rect.left, rect.top, rect.right, rect.bottom)
                    }
                }
                val metrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                if (metrics.widthPixels > 0 && metrics.heightPixels > 0) {
                    return ScreenBounds.ofSize(metrics.widthPixels, metrics.heightPixels)
                }
            }
            val fallback = appContext.resources.displayMetrics
            return ScreenBounds.ofSize(fallback.widthPixels, fallback.heightPixels)
        }

        fun register(listener: DisplayManager.DisplayListener) {
            displayManager?.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        }

        fun unregister(listener: DisplayManager.DisplayListener) {
            displayManager?.unregisterDisplayListener(listener)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    class FloatWindowView internal constructor(
        context: Context,
        private val actionListener: OnPiPActionListener,
        private val hostScaleType: Int?,
    ) : ViewGroup(context) {
        private val density = resources.displayMetrics.density
        private fun dp(value: Float): Int = (value * density).roundToInt()
        private val cornerRadius = dp(18f).toFloat()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private val handler = Handler(Looper.getMainLooper())
        private var session: Session? = null
        private var displayReader: DisplayReader? = null
        private var displayListener: DisplayManager.DisplayListener? = null
        private var renderView: View? = null
        private var hideControlsRunnable: Runnable? = null
        private var controlsAnimation: android.view.ViewPropertyAnimator? = null
        private var windowAnimation: android.view.ViewPropertyAnimator? = null
        private var exitRequested = false
        private var downX = 0f
        private var downY = 0f
        private var movedBeyondSlop = false
        private var interceptingPinch = false
        private var downOnControl = false
        private val displayRefresh = Runnable {
            val owner = session ?: return@Runnable
            val reader = displayReader ?: return@Runnable
            onDisplayChanged(owner, reader)
        }

        private val card = FrameLayout(context).apply {
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(Rect(0, 0, view.width, view.height), cornerRadius)
                }
            }
            elevation = 0f
            background = GradientDrawable().apply {
                this.cornerRadius = this@FloatWindowView.cornerRadius
                setColor(Color.BLACK)
            }
        }
        private val renderSlot = FrameLayout(context)
        private val controlsOverlay = FrameLayout(context).apply {
            visibility = GONE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            background = GradientDrawable().apply {
                this.cornerRadius = this@FloatWindowView.cornerRadius
                setColor(Color.argb(0x72, 0, 0, 0))
            }
            setOnClickListener { hideControls() }
        }
        private val pauseButton: ImageButton
        private val controlsBar: LinearLayout
        private val controlsScroller: android.widget.HorizontalScrollView
        private val previousButton: ImageButton
        private val nextButton: ImageButton
        private lateinit var expandButton: ImageButton
        private lateinit var closeButton: ImageButton

        private val gesture = FloatGestureEngine(
            applyFrame = { frame -> session?.let { applyFrame(it, frame) } },
            onTap = { if (controlsVisible) hideControls() else showControls() },
        )

        init {
            setBackgroundColor(Color.TRANSPARENT)
            // A plain ViewGroup is not clickable by default. TextureView also does not consume
            // touches, so without this the root never receives ACTION_UP and single-tap controls
            // cannot appear even though the overlay window itself is touchable.
            isClickable = true
            isFocusable = false
            addView(card, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            card.addView(renderSlot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))

            fun button(icon: Int, sizeDp: Float, label: Int, action: () -> Unit): ImageButton =
                ImageButton(context).apply {
                    setImageResource(icon)
                    contentDescription = context.getString(label)
                    tooltipText = context.getString(label)
                    setBackgroundColor(Color.TRANSPARENT)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(Color.WHITE)
                    val padding = dp(7f)
                    setPadding(padding, padding, padding, padding)
                    minimumWidth = dp(40f)
                    minimumHeight = dp(40f)
                    setOnClickListener {
                        resetControlsTimeout()
                        action()
                    }
                }

            pauseButton = button(R.drawable.player_ic_pause, 44f, R.string.common_pause) {
                actionListener.onPauseToggle()
            }
            previousButton = button(R.drawable.player_ic_prev, 40f, R.string.player_notification_previous) {
                actionListener.onPrevEpisode()
            }
            nextButton = button(R.drawable.player_ic_next, 40f, R.string.player_notification_next) {
                actionListener.onNextEpisode()
            }
            fun rowParams(sizeDp: Float) = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                marginEnd = dp(2f)
            }
            controlsBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(button(R.drawable.player_ic_replay_10, 40f, R.string.player_seek_backward) {
                    actionListener.onSeek(-10)
                }, rowParams(40f))
                addView(previousButton, rowParams(40f))
                addView(pauseButton, rowParams(44f))
                addView(nextButton, rowParams(40f))
                addView(button(R.drawable.player_ic_forward_10, 40f, R.string.player_seek_forward) {
                    actionListener.onSeek(10)
                }, rowParams(40f).apply { marginEnd = 0 })
            }
            controlsScroller = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                overScrollMode = OVER_SCROLL_NEVER
                isFillViewport = true
                addView(controlsBar, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ))
            }
            controlsOverlay.addView(controlsScroller, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(6f); leftMargin = dp(4f); rightMargin = dp(4f) })
            expandButton = button(R.drawable.ic_play_scale, 44f, R.string.detail_expand) {
                requestExit()
            }
            controlsOverlay.addView(expandButton, FrameLayout.LayoutParams(
                dp(44f), dp(44f), Gravity.CENTER,
            ))
            closeButton = button(R.drawable.player_ic_close, 40f, R.string.pip_close) {
                actionListener.onClose()
            }
            controlsOverlay.addView(closeButton, FrameLayout.LayoutParams(
                dp(40f), dp(40f), Gravity.TOP or Gravity.END,
            ).apply { topMargin = dp(4f); rightMargin = dp(4f) })
            addView(controlsOverlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        internal fun bind(owner: Session, reader: DisplayReader) {
            session = owner
            displayReader = reader
            gesture.reset(owner.frame, owner.screen, density)
            val listener = object : DisplayManager.DisplayListener {
                override fun onDisplayAdded(displayId: Int) = Unit
                override fun onDisplayRemoved(displayId: Int) = Unit
                override fun onDisplayChanged(displayId: Int) {
                    if (displayId == Display.DEFAULT_DISPLAY) {
                        // Coalesce the burst emitted during a rotation into one layout update.
                        handler.removeCallbacks(displayRefresh)
                        handler.postDelayed(displayRefresh, 32L)
                    }
                }
            }
            displayListener = listener
            reader.register(listener)
            syncPauseIcon((actionListener as? PiPStateProvider)?.isFloatPlaying()?.not() ?: false)
            updateEpisodeAvailability()
        }

        internal fun unbind() {
            exitRequested = true
            displayListener?.let { displayReader?.unregister(it) }
            displayListener = null
            displayReader = null
            handler.removeCallbacksAndMessages(null)
            // Detach listeners before cancelling: ViewPropertyAnimator reports cancellation as an
            // end event, which must never re-enter closeInternal after the session is gone.
            windowAnimation?.setListener(null)?.cancel()
            windowAnimation = null
            controlsAnimation?.setListener(null)?.cancel()
            controlsAnimation = null
            hideControlsRunnable = null
            gesture.cancel()
            session = null
        }

        internal fun onDisplayChanged(screen: ScreenBounds, frame: WindowFrame) {
            gesture.updateDisplay(screen, density, frame)
        }

        internal fun prepareForExit() {
            exitRequested = true
            hideControls(immediate = true)
            gesture.cancel()
        }

        fun playEnterAnimation() {
            alpha = 0f
            scaleX = 0.92f
            scaleY = 0.92f
            windowAnimation = animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(220L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        windowAnimation = null
                    }
                })
            windowAnimation?.start()
        }

        fun playExpandAnimation(screen: ScreenBounds, onEnd: () -> Unit) {
            var finished = false
            fun finishOnce() {
                if (finished) return
                finished = true
                windowAnimation = null
                onEnd()
            }
            val targetScale = (screen.width * 0.96f) / width.coerceAtLeast(1)
            windowAnimation?.setListener(null)?.cancel()
            windowAnimation = animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .alpha(0f)
                .setDuration(180L)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.2f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = finishOnce()
                    override fun onAnimationCancel(animation: Animator) = finishOnce()
                })
            windowAnimation?.start()
        }

        fun setRenderView(view: View) {
            renderView = view
            (view as? PlayerRenderView)?.setOverrideScaleType(RenderMeasure.SCALE_FILL_CONTAINER)
            renderSlot.addView(view, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ))
            requestLayout()
        }

        fun detachRenderView(): View? {
            val view = renderView ?: return null
            val render = view as? PlayerRenderView
            render?.setOverrideScaleType(null)
            if (hostScaleType != null) render?.setScaleType(hostScaleType)
            (view.parent as? ViewGroup)?.removeView(view)
            renderView = null
            return view
        }

        fun syncPauseIcon(isPaused: Boolean) {
            pauseButton.setImageResource(if (isPaused) R.drawable.player_ic_play else R.drawable.player_ic_pause)
            pauseButton.contentDescription = context.getString(
                if (isPaused) R.string.common_play else R.string.common_pause,
            )
        }

        fun updateEpisodeAvailability() {
            val hasPrevious = actionListener.hasPreviousEpisode()
            val hasNext = actionListener.hasNextEpisode()
            previousButton.isEnabled = hasPrevious
            nextButton.isEnabled = hasNext
            previousButton.alpha = if (hasPrevious) 1f else 0.35f
            nextButton.alpha = if (hasNext) 1f else 0.35f
        }

        val controlsVisible: Boolean
            get() = controlsOverlay.visibility == VISIBLE && controlsOverlay.alpha > 0.05f

        private fun requestExit() {
            if (!exitRequested) actionListener.onExpand()
        }

        private fun showControls() {
            if (exitRequested) return
            controlsAnimation?.setListener(null)?.cancel()
            syncPauseIcon((actionListener as? PiPStateProvider)?.isFloatPlaying()?.not() ?: false)
            updateEpisodeAvailability()
            controlsOverlay.visibility = VISIBLE
            controlsOverlay.alpha = 0f
            controlsAnimation = controlsOverlay.animate().alpha(1f).setDuration(120L)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) { controlsAnimation = null }
                })
            controlsAnimation?.start()
            resetControlsTimeout()
        }

        private fun resetControlsTimeout() {
            hideControlsRunnable?.let(handler::removeCallbacks)
            val runnable = Runnable { hideControls() }
            hideControlsRunnable = runnable
            handler.postDelayed(runnable, CONTROLS_TIMEOUT_MS)
        }

        private fun hideControls(immediate: Boolean = false) {
            hideControlsRunnable?.let(handler::removeCallbacks)
            hideControlsRunnable = null
            controlsAnimation?.setListener(null)?.cancel()
            controlsAnimation = null
            if (immediate) {
                controlsOverlay.alpha = 0f
                controlsOverlay.visibility = GONE
                return
            }
            // Hide hit-testing and pixels together. A fading but still-visible overlay would
            // swallow the next drag/tap and make single-tap dismissal feel unresponsive.
            controlsOverlay.alpha = 0f
            controlsOverlay.visibility = GONE
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            measureChildren(widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(
                getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
                getDefaultSize(suggestedMinimumHeight, heightMeasureSpec),
            )
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            val width = right - left
            val height = bottom - top
            card.layout(0, 0, width, height)
            controlsOverlay.layout(0, 0, width, height)
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            // Track the primary pointer even when a control button consumes DOWN. This lets the
            // parent take over after touch slop instead of trapping drags inside the overlay.
            if (!exitRequested && event.actionMasked == MotionEvent.ACTION_DOWN) {
                val down = pointer(event, event.actionIndex)
                downX = down.x
                downY = down.y
                movedBeyondSlop = false
                interceptingPinch = false
                downOnControl = controlsVisible && isPointOnControl(event.getX(event.actionIndex), event.getY(event.actionIndex))
                session?.let { gesture.down(pointer(event, event.actionIndex), it.frame) }
            }
            return super.dispatchTouchEvent(event)
        }

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (exitRequested) return true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    // dispatchTouchEvent initialized the gesture before child delivery.
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 2 && gesture.mode != FloatGestureEngine.Mode.PINCH) {
                        val owner = session ?: return false
                        gesture.secondDown(pointer(event, 0), pointer(event, 1), owner.frame)
                        interceptingPinch = true
                        movedBeyondSlop = true
                        hideControls(immediate = true)
                        return true
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val current = pointer(event, event.actionIndex)
                    if (!movedBeyondSlop &&
                        (abs(current.x - downX) > touchSlop || abs(current.y - downY) > touchSlop)
                    ) {
                        movedBeyondSlop = true
                        interceptingPinch = true
                        // The child receives ACTION_CANCEL before this MOVE reaches onTouchEvent.
                        // Rebase the drag at the current pointer so the first slop-crossing sample
                        // is not applied as a large jump from the original DOWN position.
                        gesture.rebaseDrag(current)
                        return true
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    gesture.cancel()
                    downOnControl = false
                }
            }
            return interceptingPinch
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (session == null) return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (gesture.mode == FloatGestureEngine.Mode.IDLE) {
                        val owner = session ?: return false
                        gesture.down(pointer(event, event.actionIndex), owner.frame)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (event.pointerCount == 2 && gesture.mode != FloatGestureEngine.Mode.PINCH) {
                        val owner = session ?: return true
                        gesture.secondDown(pointer(event, 0), pointer(event, 1), owner.frame)
                        movedBeyondSlop = true
                        hideControls(immediate = true)
                    }
                }
                MotionEvent.ACTION_MOVE -> gesture.move(pointers(event))
                MotionEvent.ACTION_POINTER_UP -> {
                    val lifted = event.getPointerId(event.actionIndex)
                    val remainingIndex = if (event.actionIndex == 0) 1 else 0
                    val remaining = if (remainingIndex < event.pointerCount) pointer(event, remainingIndex) else null
                    gesture.pointerUp(lifted, remaining)
                }
                MotionEvent.ACTION_UP -> {
                    val suppressTap = downOnControl
                    gesture.up(event.getPointerId(event.actionIndex), movedBeyondSlop || suppressTap)
                    if (!suppressTap) performClick()
                    downOnControl = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    gesture.cancel()
                    downOnControl = false
                }
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun isPointOnControl(x: Float, y: Float): Boolean {
            val rowHit = (0 until controlsBar.childCount).any { index ->
                val button = controlsBar.getChildAt(index)
                val left = controlsScroller.left + controlsBar.left + button.left - controlsScroller.scrollX
                val top = controlsScroller.top + controlsBar.top + button.top
                x >= left && x <= left + button.width && y >= top && y <= top + button.height
            }
            return rowHit || listOf(expandButton, closeButton).any { view ->
                x >= view.left && x <= view.right && y >= view.top && y <= view.bottom
            }
        }

        private fun pointer(event: MotionEvent, index: Int): FloatWindowGeometry.Pointer {
            val x: Float
            val y: Float
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                x = event.getRawX(index)
                y = event.getRawY(index)
            } else {
                // Before API 29 only pointer-zero raw coordinates exist. The overlay's window
                // origin is authoritative; local coordinates plus that origin share one stable
                // screen coordinate space even while WindowManager updates the layout.
                val origin = session?.frame
                x = event.getX(index) + (origin?.x ?: left)
                y = event.getY(index) + (origin?.y ?: top)
            }
            return FloatWindowGeometry.Pointer(event.getPointerId(index), x, y)
        }

        private fun pointers(event: MotionEvent): List<FloatWindowGeometry.Pointer> =
            ArrayList<FloatWindowGeometry.Pointer>(event.pointerCount).also { result ->
                for (index in 0 until event.pointerCount) result += pointer(event, index)
            }

        private companion object {
            const val CONTROLS_TIMEOUT_MS = 4_000L
        }
    }
}

interface OnPiPActionListener {
    fun onPauseToggle()
    fun onSeek(seconds: Int)
    fun onPrevEpisode()
    fun onNextEpisode()
    fun onExpand()
    fun onClose()

    /** Optional episode availability used to disable controls at list boundaries. */
    fun hasPreviousEpisode(): Boolean = true
    fun hasNextEpisode(): Boolean = true
}

/** Host-provided playback state used whenever floating controls become visible. */
interface PiPStateProvider {
    fun isFloatPlaying(): Boolean
}