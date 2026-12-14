package com.github.avbox.osc.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import com.github.avbox.osc.R
import com.github.avbox.osc.util.AppLog
import com.github.avbox.osc.util.DiagLog
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 悬浮小窗管理器：纯 View reparent 架构。
 *
 * 核心：悬浮窗显示时把播放页的 renderView 从 playerFrame 摘下挂进悬浮窗；
 * 返回播放页时反向挂回。全程不调 addDisplay / release / detachVideoSurface，
 * TextureView 的 onSurfaceTextureDestroyed 返回 false（surface 不销毁），
 * 播放器对 surface 的绑定不受 View 层级变化影响 —— 无黑屏、无重连。
 *
 * 交互：单击呼出/隐藏控件条（暂停/快退/快进/上集/下集/返回/关闭），
 * 拖动移动，双指缩放。出现时淡入+缩放动画。
 */
object PiPFloatManager {

    private var windowManager: WindowManager? = null
    private var floatView: FloatWindowView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    var listener: OnPiPActionListener? = null

    val isShowing: Boolean get() = floatView != null

    fun updatePosition(x: Int, y: Int) {
        val params = layoutParams ?: return
        val view = floatView ?: return
        params.x = x.coerceIn(0, view.maxX)
        params.y = y.coerceIn(0, view.maxY)
        windowManager?.updateViewLayout(view, params)
    }

    fun updateSize(width: Int, height: Int) {
        val params = layoutParams ?: return
        val view = floatView ?: return
        params.width = width.coerceAtLeast(1)
        params.height = height.coerceAtLeast(1)
        windowManager?.updateViewLayout(view, params)
    }

    /**
     * 双指手势专用：尺寸+位置合并为一次 updateViewLayout。
     * 边界裁剪用本次新尺寸与实时屏幕尺寸算（不能用 view.maxX——它基于上一帧
     * measuredWidth，缩放途中逐帧变化 = 乱跳根源，旧版实测教训）。
     */
    fun updateWindow(width: Int, height: Int, x: Int, y: Int) {
        val params = layoutParams ?: return
        val view = floatView ?: return
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val screen = view.liveScreen
        params.width = w
        params.height = h
        params.x = x.coerceIn(0, (screen.x - w).coerceAtLeast(0))
        params.y = y.coerceIn(0, (screen.y - h).coerceAtLeast(0))
        windowManager?.updateViewLayout(view, params)
    }

    fun layoutParamsCopy(): WindowManager.LayoutParams? = layoutParams

    /** 由宿主驱动暂停按钮图标。 */
    fun syncPauseIcon(isPaused: Boolean) {
        floatView?.syncPauseIcon(isPaused)
    }

    /**
     * 显示悬浮窗。[hostView] = 播放页 renderView（将被 reparent 进悬浮窗）。
     * [videoW]/[videoH] = 视频原始尺寸，用于按真实比例定窗口大小（画面自适应）。
     * 失败返回 false（无权限等），宿主需保持原状。
     */
    fun show(
        context: Context,
        hostView: View,
        videoW: Int,
        videoH: Int,
        listener: OnPiPActionListener,
        onFailed: ((View) -> Unit)? = null,
    ): Boolean {
        if (floatView != null) return true
        this.listener = listener
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return false
        windowManager = wm

        // 先把渲染视图摘出挂进悬浮窗视图（surface 不销毁，画面继续），
        // 但暂不 addView——等屏幕旋转稳定后再按真实尺寸建窗（见 showWhenStable）。
        val view = FloatWindowView(context, this)
        (hostView.parent as? ViewGroup)?.removeView(hostView)
        view.setRenderView(hostView)
        floatView = view
        pendingHostView = hostView
        showWhenStable(context, wm, view, videoW, videoH, onFailed)
        return true
    }

    private var pendingHostView: View? = null
    private var stableCheckRunnable: Runnable? = null

    /**
     * 等屏幕方向稳定再建窗：横屏 home 时桌面要转回竖屏，onUserLeaveHint 时刻
     * displayMetrics 还是横屏旧值。轮询比较相邻两次读数，连续一致即认为旋转完成，
     * 按当时真实尺寸建窗 + 播放入场动画（动画期间完成首帧加载）。
     * 竖屏 home 不旋转，首次检查即稳定，几乎无延迟。
     */
    private fun showWhenStable(
        context: Context,
        wm: WindowManager,
        view: FloatWindowView,
        videoW: Int,
        videoH: Int,
        onFailed: ((View) -> Unit)?,
    ) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // 关键：不能只等 displayMetrics「稳定」——横屏 home 时 Activity 已 onStop，
        // 它的 displayMetrics 冻结在横屏值(2448x1080)永远不变，轮询会误判「已稳定」
        // 而拿旧值建窗（日志实锤 screen=2448x1080）。必须等系统侧真实旋转完成：
        // DisplayManager.getDisplay(DEFAULT_DISPLAY).rotation 跟窗口系统走，不冻结。
        // 目标方向 = 桌面方向。home 后桌面是竖屏（华硕桌面锁竖屏），等 rotation 回到
        // 竖屏(0/180)再建窗；若桌面本身横屏（平板/横屏桌面）则等 metrics 与 rotation 一致。
        val dmr = context.applicationContext.getSystemService(Context.DISPLAY_SERVICE)
            as? android.hardware.display.DisplayManager
        // home 时刻的系统 rotation 与方向。横屏 home 时桌面要转竖屏，但旋转有延迟——
        // 此刻 rotation 可能还没变。等它「离开横屏」再建窗；竖屏 home 不旋转立即出。
        val startRot = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0
        val startLandscape = startRot == android.view.Surface.ROTATION_90 || startRot == android.view.Surface.ROTATION_270
        var tries = 0
        val check = object : Runnable {
            override fun run() {
                if (floatView !== view) return
                tries++
                val rot = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.rotation ?: 0
                val rotLandscape = rot == android.view.Surface.ROTATION_90 || rot == android.view.Surface.ROTATION_270
                // 就绪：当前方向已不是 home 时的横屏（旋转完成），或 home 时本就竖屏，或兜底
                val ready = !rotLandscape || !startLandscape || tries >= 30
                if (ready) {
                    val dm = context.resources.displayMetrics
                    val longSide = maxOf(dm.widthPixels, dm.heightPixels)
                    val shortSide = minOf(dm.widthPixels, dm.heightPixels)
                    val realW = if (rotLandscape) longSide else shortSide
                    val realH = if (rotLandscape) shortSide else longSide
                    DiagLog.i("PIP", "float stable rot=$rot startLandscape=$startLandscape tries=$tries -> ${realW}x$realH")
                    buildWindow(context, wm, view, videoW, videoH, realW, realH, onFailed)
                } else {
                    handler.postDelayed(this, 40L)
                }
            }
        }
        handler.postDelayed(check, 40L)
    }

    private fun buildWindow(
        context: Context,
        wm: WindowManager,
        view: FloatWindowView,
        videoW: Int,
        videoH: Int,
        screenW: Int,
        screenH: Int,
        onFailed: ((View) -> Unit)?,
    ) {
        if (floatView !== view) return
        // 窗口宽基于屏幕短边（横竖屏小窗一样大），高按视频真实比例。
        val shortSide = minOf(screenW, screenH)
        val w = (shortSide * 0.62f).toInt()
        val ratio = if (videoW > 0 && videoH > 0) videoH.toFloat() / videoW else 9f / 16f
        val minH = (w * 0.4f).toInt()
        val maxH = maxOf((screenH * 0.5f).toInt(), minH)
        val h = (w * ratio).roundToInt().coerceIn(minH, maxH)

        val params = WindowManager.LayoutParams().apply {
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
            width = w
            height = h
            x = ((screenW - w) / 2)
            y = ((screenH * 0.62f) - h / 2f).roundToInt()
        }
        layoutParams = params
        try {
            wm.addView(view, params)
        } catch (t: Throwable) {
            AppLog.e("PiPFloat", t)
            DiagLog.e("PIP", "float denied: ${t.message}")
            // 建窗失败：把渲染视图还回宿主（否则画面丢失）
            val hv = pendingHostView
            floatView = null
            pendingHostView = null
            if (hv != null) {
                view.detachRenderView()
                onFailed?.invoke(hv)
            }
            return
        }
        pendingHostView = null
        view.playEnterAnimation()
        DiagLog.i("PIP", "float shown ${w}x$h screen=${screenW}x$screenH video=${videoW}x$videoH")
    }

    /** 关闭悬浮窗，[onDetached] 在渲染视图被摘出后回调（宿主负责挂回 playerFrame）。 */
    fun hide(onDetached: (View) -> Unit) {
        val view = floatView ?: return
        val host = view.detachRenderView()
        try {
            windowManager?.removeView(view)
        } catch (t: Throwable) {
            AppLog.e("PiPFloat", t)
        }
        floatView = null
        layoutParams = null
        DiagLog.i("PIP", "float hidden")
        host?.let(onDetached)
    }

    /**
     * 带过渡动画的收起：小窗放大淡出 → 动画结束摘出渲染视图回调宿主挂回。
     * 用于"扩大回播放页"，画面连续无生硬跳变。
     */
    fun hideWithExpandAnimation(onDetached: (View) -> Unit) {
        val view = floatView ?: return
        view.playExpandAnimation {
            hide(onDetached)
        }
    }

    /**
     * 悬浮窗视图：大圆角卡片 + 渲染槽 + 控件条（单击呼出）+ 手动手势。
     */
    @SuppressLint("ClickableViewAccessibility")
    class FloatWindowView(context: Context, private val manager: PiPFloatManager) :
        ViewGroup(context) {

        private val density = resources.displayMetrics.density
        private fun dp(v: Float): Int = (v * density).toInt()
        private val cornerRadius = dp(18f).toFloat() // 大圆角
        // 阴影留白：比旧版 3dp 大很多，给柔和模糊投影足够扩散区，避免被窗口边缘硬裁切（旧版发糙根源）
        private val shadowMargin = dp(14f)

        // 柔和阴影层：自绘高斯模糊圆角矩形。旧版用 elevation 在透明窗内投影会被窗边缘裁切、发糙发脏；
        // 这里自己画：三层由浅入深的圆角矩形叠加 + 底部略下偏，呈现均匀柔边。
        private val shadowView = object : View(context) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            private val rect = android.graphics.RectF()

            override fun onDraw(canvas: android.graphics.Canvas) {
                super.onDraw(canvas)
                val w = width.toFloat()
                val h = height.toFloat()
                // 阴影范围：四周留白内缩，底部多向下偏一点（模拟光源在上方的自然落影）
                val l = shadowMargin.toFloat()
                val t = shadowMargin.toFloat()
                val r = w - shadowMargin
                val b = h - shadowMargin * 0.55f
                rect.set(l, t, r, b)
                // 三层叠加：外层最淡最大、中层居中、内层最深最小收口；每层都是圆角矩形，边缘柔和收束
                paint.color = android.graphics.Color.argb(26, 0, 0, 0)
                canvas.drawRoundRect(rect.left - 5f, rect.top, rect.right + 5f, rect.bottom + 4f, cornerRadius + 5f, cornerRadius + 5f, paint)
                paint.color = android.graphics.Color.argb(46, 0, 0, 0)
                canvas.drawRoundRect(rect.left - 3f, rect.top, rect.right + 3f, rect.bottom + 3f, cornerRadius + 3f, cornerRadius + 3f, paint)
                paint.color = android.graphics.Color.argb(84, 0, 0, 0)
                canvas.drawRoundRect(rect.left, rect.top, rect.right, rect.bottom, cornerRadius, cornerRadius, paint)
            }
        }

        // 圆角卡片容器：渲染槽和控件都在它里面，整体圆角裁剪。阴影自绘，故 elevation 归零避免双层脏影。
        private val card = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }.apply {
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

        // 渲染槽：renderView reparent 进这里
        private val renderSlot = FrameLayout(context)

        private var renderView: View? = null

        // ===== 控件条（单击呼出，再单击隐藏）=====
        private val controlsOverlay = FrameLayout(context).apply {
            visibility = GONE
            setBackgroundColor(Color.argb(0x66, 0, 0, 0)) // 半透明遮罩让按钮清晰
        }
        private val pauseBtn: ImageButton
        private val controlsBar: LinearLayout

        // 拖动边界用「视图所在窗口」的实时屏幕尺寸：view.context 是 Activity（visual context），
        // 其 display 跟窗口系统走；home 后 resources.displayMetrics 可能冻结在横屏配置
        // （heightPixels=1080 但桌面已竖屏 2448），导致 maxY 算小、只能上半屏拖。
        // 不用 Application context（非 visual，.display 会抛异常）。
        // 拖动边界用系统级 Display 的实时尺寸（DisplayManager.getDisplay，不依赖
        // Activity context——home 后 Activity displayMetrics/display 都可能冻结在横屏值）。
        val liveScreen: android.graphics.Point
            get() {
                val dmr = context.applicationContext.getSystemService(Context.DISPLAY_SERVICE)
                    as? android.hardware.display.DisplayManager
                val d = dmr?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
                if (d != null) {
                    val m = android.util.DisplayMetrics()
                    @Suppress("DEPRECATION")
                    d.getRealMetrics(m)
                    if (m.widthPixels > 0 && m.heightPixels > 0) {
                        return android.graphics.Point(m.widthPixels, m.heightPixels)
                    }
                }
                val dm = resources.displayMetrics
                return android.graphics.Point(dm.widthPixels, dm.heightPixels)
            }
        val maxX: Int get() = (liveScreen.x - measuredWidth).coerceAtLeast(0)
        val maxY: Int get() = (liveScreen.y - measuredHeight).coerceAtLeast(0)

        private val touchSlop = android.view.ViewConfiguration.get(context).scaledTouchSlop
        private val mainHandler = Handler(Looper.getMainLooper())
        private var hideControlsRunnable: Runnable? = null

        init {
            setBackgroundColor(Color.TRANSPARENT)
            // 阴影层置底：先加、后布局到全窗，与卡片共用同一留白（onLayout 里定位）
            addView(shadowView, generateDefaultLayoutParams())
            addView(card, generateDefaultLayoutParams())
            card.addView(renderSlot, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))

            // 控件按钮工厂
            fun mk(icon: Int, sizeDp: Float, onClick: () -> Unit): ImageButton =
                ImageButton(context).apply {
                    setImageResource(icon)
                    setBackgroundColor(Color.TRANSPARENT)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setColorFilter(Color.WHITE)
                    val pad = dp(6f)
                    setPadding(pad, pad, pad, pad)
                    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply {
                        marginEnd = dp(6f)
                    }
                    setOnClickListener { onClick() }
                }

            pauseBtn = mk(R.drawable.player_ic_pause, 44f) { manager.listener?.onPauseToggle() }
            // 中央行：上集 / 播放暂停 / 下集，与快退快进同一水平（底部偏上）
            controlsBar = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                addView(mk(R.drawable.player_ic_prev, 36f) { manager.listener?.onPrevEpisode() })
                addView(pauseBtn)
                addView(mk(R.drawable.player_ic_next, 36f) { manager.listener?.onNextEpisode() })
            }
            controlsOverlay.addView(controlsBar, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(2f) })
            // 快退/快进：左下 / 右下角
            val rewindBtn = mk(R.drawable.player_ic_replay_10, 26f) { manager.listener?.onSeek(-10) }
            val forwardBtn = mk(R.drawable.player_ic_forward_10, 26f) { manager.listener?.onSeek(10) }
            controlsOverlay.addView(rewindBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START
            ).apply { leftMargin = dp(8f); bottomMargin = dp(6f) })
            controlsOverlay.addView(forwardBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END
            ).apply { rightMargin = dp(8f); bottomMargin = dp(6f) })
            // 放大（返回播放页）：画面正中心
            val expandBtn = mk(R.drawable.ic_play_scale, 30f) { manager.listener?.onExpand() }
            controlsOverlay.addView(expandBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            // 退出（关闭）：右上角
            val closeBtn = mk(R.drawable.player_ic_close, 26f) { manager.listener?.onClose() }
            controlsOverlay.addView(closeBtn, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply { topMargin = dp(4f); rightMargin = dp(6f) })
            // 点遮罩空白处 = 隐藏控件
            controlsOverlay.setOnClickListener { hideControls() }
            card.addView(controlsOverlay, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }

        /** 出现动画：淡入 + 轻微放大，动画期间完成首帧加载，避免突兀。 */
        fun playEnterAnimation() {
            // 入场动画放慢：home 后屏幕旋转/首帧加载在动画期间完成，
            // 用户看到小窗时画面已就绪，无割裂。
            alpha = 0f
            scaleX = 0.8f
            scaleY = 0.8f
            animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(420L)
                .setInterpolator(android.view.animation.DecelerateInterpolator(1.5f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        DiagLog.i("PIP", "float enter animation done")
                    }
                })
                .start()
        }

        /**
         * 扩大回播放页的过渡动画：小窗放大+淡出到屏幕中央，
         * 动画结束回调宿主挂回渲染视图（画面连续，无生硬跳变）。
         */
        fun playExpandAnimation(onEnd: () -> Unit) {
            val dm = resources.displayMetrics
            // 目标：放大到接近全屏宽（保持比例），居中
            val targetScale = (dm.widthPixels * 0.96f) / width.coerceAtLeast(1)
            animate()
                .scaleX(targetScale)
                .scaleY(targetScale)
                .alpha(0f)
                .setDuration(300L)
                .setInterpolator(android.view.animation.AccelerateInterpolator(1.2f))
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        onEnd()
                    }
                })
                .start()
        }

        fun setRenderView(view: View) {
            renderView = view
            // 画面自适应：MATCH_PARENT 让视图填满窗口（窗口已按视频比例定尺寸，无变形）。
            // 通过 kernel 接口改，不动 currentScaleType，挂回时自动恢复宿主配置。
            (view as? com.github.avbox.osc.player.host.PlayerRenderView)?.setScaleType(
                com.github.avbox.osc.player.host.RenderMeasure.SCALE_MATCH_PARENT
            )
            renderSlot.addView(
                view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            )
            requestLayout()
            invalidate()
        }

        fun detachRenderView(): View? {
            val view = renderView ?: return null
            (view.parent as? ViewGroup)?.removeView(view)
            renderView = null
            return view
        }

        fun syncPauseIcon(isPaused: Boolean) {
            // 播放中显示暂停图标（点击可暂停），暂停时显示播放图标（点击可继续）
            pauseBtn.setImageResource(
                if (isPaused) R.drawable.player_ic_play else R.drawable.player_ic_pause
            )
        }

        private fun showControls() {
            // 每次呼出都按真实播放状态刷新图标（避免暂停/继续后图标不同步）
            manager.listener?.let { l ->
                if (l is com.github.avbox.osc.player.PiPStateProvider) {
                    syncPauseIcon(!l.isFloatPlaying())
                }
            }
            controlsOverlay.visibility = VISIBLE
            controlsOverlay.alpha = 0f
            controlsOverlay.animate().alpha(1f).setDuration(150L).start()
            hideControlsRunnable?.let { mainHandler.removeCallbacks(it) }
            hideControlsRunnable = Runnable { hideControls() }
            mainHandler.postDelayed(hideControlsRunnable!!, 4000L)
            DiagLog.i("PIP", "float controls shown")
        }

        private fun hideControls() {
            hideControlsRunnable?.let { mainHandler.removeCallbacks(it) }
            controlsOverlay.animate()
                .alpha(0f)
                .setDuration(150L)
                .withEndAction { controlsOverlay.visibility = GONE }
                .start()
        }

        val controlsVisible: Boolean get() = controlsOverlay.visibility == VISIBLE

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            measureChildren(widthMeasureSpec, heightMeasureSpec)
            setMeasuredDimension(
                getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
                getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
            )
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val w = r - l
            val h = b - t
            // 阴影层铺满整窗（绘制时内部已留白），卡片在其留白区内，与旧版 3dp 硬阴影共用同一布局位
            shadowView.layout(0, 0, w, h)
            card.layout(shadowMargin, shadowMargin, w - shadowMargin, h - shadowMargin)
        }

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            // 只拦截双指（缩放）；单指永远交给子视图（按钮/遮罩），否则控件全失效
            return ev.pointerCount >= 2
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            handleGesture(event)
            return true
        }

        // ============ 手动手势 ============

        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false
        private var initDist = 0f
        private var initWidth = 0
        private var initHeight = 0
        // 双指基线（第二指落下瞬间一次性快照，之后每帧只做绝对计算，绝不用当前窗位置迭代）：
        // initWinX/Y=初始左上角；initMidX/Y=初始两指中点（屏幕绝对坐标）；
        // anchorFx/Fy=初始中点在初始窗口内的归一化相对位置（缩放锚点）。
        private var initWinX = 0
        private var initWinY = 0
        private var initMidX = 0f
        private var initMidY = 0f
        private var anchorFx = 0.5f
        private var anchorFy = 0.5f
        // 低版本（API<29 无 getRawX(i) 数组重载）专用：基线时刻的 getX 中点与锚点；
        // MOVE 帧只累加手指相对位移（screenX 差值），不读取任何逐帧变化的窗位置。
        private var initLocalMidX = 0f
        private var initLocalMidY = 0f
        private var lastLocalMidX = 0f
        private var lastLocalMidY = 0f
        private var pinchDeltaX = 0f
        private var pinchDeltaY = 0f

        /**
         * 双指基线快照：指距、初始尺寸、初始位置、初始中点、锚点全部取同一时刻值。
         * 锚点 = 初始中点在初始窗口内的相对位置；手指落在窗外（钳制后）退化为就近边缘锚点，
         * 仍连续不跳变。
         */
        private fun beginPinch(event: MotionEvent) {
            initDist = pointerDistance(event)
            val p = manager.layoutParamsCopy() ?: return
            initWidth = p.width
            initHeight = p.height
            initWinX = p.x
            initWinY = p.y
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                initMidX = (event.getRawX(0) + event.getRawX(1)) / 2f
                initMidY = (event.getRawY(0) + event.getRawY(1)) / 2f
            } else {
                // 低版本：基线时刻 getX(i)+窗位置同刻求值即真屏幕中点；同时记 getX 中点作增量原点。
                initMidX = (event.getX(0) + event.getX(1)) / 2f + initWinX
                initMidY = (event.getY(0) + event.getY(1)) / 2f + initWinY
                initLocalMidX = (event.getX(0) + event.getX(1)) / 2f
                initLocalMidY = (event.getY(0) + event.getY(1)) / 2f
                lastLocalMidX = initLocalMidX
                lastLocalMidY = initLocalMidY
                pinchDeltaX = 0f
                pinchDeltaY = 0f
            }
            anchorFx = if (initWidth > 0) ((initMidX - initWinX) / initWidth).coerceIn(0f, 1f) else 0.5f
            anchorFy = if (initHeight > 0) ((initMidY - initWinY) / initHeight).coerceIn(0f, 1f) else 0.5f
        }

        private fun handleGesture(event: MotionEvent) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (event.pointerCount >= 2) {
                        beginPinch(event)
                    } else {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        moved = false
                    }
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    // 第二指落下：初始化双指基线（ACTION_DOWN 时只有单指，不会进双指分支）
                    if (event.pointerCount >= 2) {
                        beginPinch(event)
                        moved = true // 防止缩放结束抬手误判单击
                    }
                }

                MotionEvent.ACTION_MOVE -> {
                    if (event.pointerCount >= 2) {
                        if (initDist > 0f && initWidth > 0) {
                            // 尺寸：完全由指距相对基线的比值决定（钳制上下限与锚点一致）。
                            // 先算目标宽高再反推钳制后有效缩放，下面的位置公式用同一缩放，
                            // 保证撞到上下限时窗口不漂移。
                            val rawScale = pointerDistance(event) / initDist
                            val ratio = if (initHeight > 0) initHeight.toFloat() / initWidth else 9f / 16f
                            var newW = (initWidth * rawScale).roundToInt().coerceIn(160, 1080)
                            val effScale = newW.toFloat() / initWidth
                            var newH = (initHeight * effScale).roundToInt().coerceAtLeast(1)
                            if (newH < 1) { newH = 1; newW = (newH / ratio).roundToInt().coerceAtLeast(1) }
                            // 位置：起始基线绝对计算，一步到位：
                            //   新左上 = 初始左上 + (当前中点 - 初始中点) - (新尺寸-初始尺寸)*锚点比例
                            // API29+：中点取屏幕绝对坐标（getRawX(i)），与基线同源同尺。
                            // API<29：逐帧只累加手指相对位移（当前 getX 中点 - 上帧 getX 中点），
                            // 位移本身与窗位置无关；绝不读逐帧变化的 params，避免旧版迭代漂移。
                            val dMidX: Float
                            val dMidY: Float
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                val midX = (event.getRawX(0) + event.getRawX(1)) / 2f
                                val midY = (event.getRawY(0) + event.getRawY(1)) / 2f
                                dMidX = midX - initMidX
                                dMidY = midY - initMidY
                            } else {
                                val localMidX = (event.getX(0) + event.getX(1)) / 2f
                                val localMidY = (event.getY(0) + event.getY(1)) / 2f
                                pinchDeltaX += localMidX - lastLocalMidX
                                pinchDeltaY += localMidY - lastLocalMidY
                                lastLocalMidX = localMidX
                                lastLocalMidY = localMidY
                                dMidX = pinchDeltaX
                                dMidY = pinchDeltaY
                            }
                            val newX = initWinX + dMidX.roundToInt() - ((newW - initWidth) * anchorFx).roundToInt()
                            val newY = initWinY + dMidY.roundToInt() - ((newH - initHeight) * anchorFy).roundToInt()
                            manager.updateWindow(newW, newH, newX, newY)
                        }
                    } else {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) moved = true
                        if (moved) {
                            val params = manager.layoutParamsCopy() ?: return
                            manager.updatePosition(params.x + dx.roundToInt(), params.y + dy.roundToInt())
                            downRawX = event.rawX
                            downRawY = event.rawY
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        // 单击：呼出/隐藏控件（不再直接扩大）
                        if (controlsVisible) hideControls() else showControls()
                    }
                    moved = false
                    initDist = 0f
                }

                MotionEvent.ACTION_CANCEL -> {
                    moved = false
                    initDist = 0f
                }
            }
        }

        private fun pointerDistance(e: MotionEvent): Float {
            val dx = e.getX(0) - e.getX(1)
            val dy = e.getY(0) - e.getY(1)
            return sqrt(dx * dx + dy * dy)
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
}

/** 宿主可选实现：提供真实播放状态，供控件呼出时刷新暂停图标。 */
interface PiPStateProvider {
    fun isFloatPlaying(): Boolean
}
