@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.github.avbox.osc.ui

import android.content.res.Configuration
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import coil3.request.transitionFactory
import kotlin.math.roundToInt
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.github.avbox.osc.R
import com.github.avbox.osc.player.state.PlayerUiState
import com.github.avbox.osc.ui.player.CastSheet
import com.github.avbox.osc.ui.components.HomeBackdrop
import com.github.avbox.osc.ui.components.ImagePalette
import com.github.avbox.osc.ui.components.LoadState
import com.github.avbox.osc.ui.components.LoadStateBox
import com.github.avbox.osc.ui.components.LocalTopBarGlassBackdrop
import com.github.avbox.osc.ui.components.PosterBackdrop
import com.github.avbox.osc.ui.components.VodCardMenu
import com.github.avbox.osc.ui.components.rememberVodCardMenuState
import com.github.avbox.osc.ui.theme.AppThemeState
import com.github.avbox.osc.ui.settings.UiSettingsState
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.github.avbox.osc.ui.page.jumpToSearch

private const val EntrySlideDurationMs = 300
private const val ContentSlideRatio = 0.2f

private const val FlatScrollScrimAlpha = 0.45f

private val FlatPageScrimStops = arrayOf(
    0f to Color.Black.copy(alpha = 0.05f),
    0.45f to Color.Black.copy(alpha = 0.28f),
    0.75f to Color.Black.copy(alpha = 0.48f),
    1f to Color.Black.copy(alpha = 0.62f),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DetailScreen(activity: DetailActivity, vm: DetailViewModel) {
    val menuContext = LocalContext.current
    val pageState by vm.pageState.collectAsState()
    val full by vm.fullScreen.collectAsState()
    val rotating by vm.rotating.collectAsState()
    val playSignal by vm.playSignal.collectAsState()
    val enteringFullscreen by vm.enteringFullscreen.collectAsState()
    val exitingFullscreen by vm.exitingFullscreen.collectAsState()
    val vodMenu = rememberVodCardMenuState(
        lookupCollected = vm::isVideoCollected,
        onCollectToggle = vm::toggleVideoCollect,
    )

    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val heroFadePx = with(density) { HeroScrollFadeDistance.roundToPx() }
    val heroProgress by remember(listState, heroFadePx) {
        derivedStateOf {
            heroScrollProgress(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                heroFadePx,
            )
        }
    }
    val heroGone by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex > 0 }
    }
    val configuration = LocalConfiguration.current
    val flatHero = flatHeroLayout(
        configuration.smallestScreenWidthDp,
        configuration.screenWidthDp,
        configuration.screenHeightDp,
    )
    LaunchedEffect(heroGone, flatHero) { activity.setStatusBarIconsLight(heroGone && !flatHero) }

    val isLandscapeNow = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val fullBox = DetailFullScreenFrame.fullBox(rotating, full, isLandscapeNow)
    val inTransition = enteringFullscreen || exitingFullscreen
    var slideWidthPx by remember { mutableFloatStateOf(0f) }

    val container = activity.playContainer
    val scope = rememberCoroutineScope()
    var backdropPic by remember { mutableStateOf("") }
    var backdropSeed by remember { mutableStateOf<Int?>(null) }
    val pendingPic = vm.pendingPicture
    val backdropSource = backdropPic.ifEmpty { pendingPic }
    val backdropSeedArgb = backdropSeed ?: HomeBackdrop.seedOf(pendingPic)
    val darkTheme = AppThemeState.isDark(isSystemInDarkTheme()) || flatHero
    val schemeSeed = backdropSeedArgb ?: if (flatHero) AppThemeState.config.seedArgb else null
    val colorScheme = schemeSeed?.let { argb ->
        remember(argb, darkTheme) {
            AppThemeState.customScheme(argb, darkTheme, AppThemeState.config.style)
        }
    } ?: MaterialTheme.colorScheme

    LaunchedEffect(pageState) {
        if (pageState is DetailViewModel.PageState.Loading) {
            // 秒进：Loading 时不清空背景，保留首页带来的封面（pendingPic）做底，
            // 转圈叠在已有封面上而非白屏等。数据到了 Ready 再由 DetailContent 更新。
            // backdropPic 仅清掉上一部剧的残留（pendingPic 始终是当前剧首页封面）。
            backdropPic = ""
        }
    }

    LaunchedEffect(pageState) {
        if (pageState is DetailViewModel.PageState.Ready) {
            withFrameNanos { }
            withFrameNanos { }
            activity.preheatWebView()
        }
    }

    // A2：播放模式变化（Inline↔Fullscreen↔Detail）时刷新 previewMode 与方向策略
    val playModeForEffect by vm.playMode.collectAsState()
    LaunchedEffect(playModeForEffect) {
        activity.applyPreviewModeForCurrentStatePublic()
        com.github.avbox.osc.util.DiagLog.i("PLAY", "playMode=$playModeForEffect")
    }

    // morph 飞行海报动画进度：0=大hero态，1=内嵌态（上游驱动：进入slow/退出default/全屏fast）
    val morph = remember { androidx.compose.animation.core.Animatable(if (playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Inline) 1f else 0f) }
    val morphProgress: () -> Float = remember(morph) { { morph.value.coerceIn(0f, 1f) } }
    val morphSlowSpec = com.github.avbox.osc.ui.components.motionSlowSpatialSpec<Float>()
    val morphDefaultSpec = com.github.avbox.osc.ui.components.motionSpatialSpec<Float>()
    val morphFastSpec = com.github.avbox.osc.ui.components.motionFastSpatialSpec<Float>()
    var lastPlayMode by remember { mutableStateOf(playModeForEffect) }
    LaunchedEffect(playModeForEffect) {
        val from = lastPlayMode
        lastPlayMode = playModeForEffect
        val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        val animate = atTop && !flatHero
        when {
            playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Inline && morph.value < 1f -> {
                if (from == com.github.avbox.osc.ui.DetailPlayMode.Detail && !atTop) listState.scrollToItem(0)
                if (animate) morph.animateTo(1f, morphSlowSpec) else morph.snapTo(1f)
            }
            playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Detail && morph.value > 0f -> {
                if (from == com.github.avbox.osc.ui.DetailPlayMode.Inline && !atTop) listState.scrollToItem(0)
                if (animate) morph.animateTo(0f, morphDefaultSpec) else morph.snapTo(0f)
            }
            playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Fullscreen -> {
                val target = if (from == com.github.avbox.osc.ui.DetailPlayMode.Inline) 1f else 0f
                if (morph.value != target) morph.animateTo(target, morphFastSpec)
            }
        }
    }

    // 上游：内嵌模式先等 morph 飞行海报落位(>=0.92)再创建播放器，画面与海报同刻到位
    suspend fun awaitInlineLanding(): Boolean {
        if (vm.playMode.value != com.github.avbox.osc.ui.DetailPlayMode.Inline) return true
        androidx.compose.runtime.snapshotFlow { morph.value }.first { it >= com.github.avbox.osc.ui.DetailInlineSettleProgress }
        return vm.playMode.value != com.github.avbox.osc.ui.DetailPlayMode.Detail
    }

    LaunchedEffect(full, playSignal) {
        if (activity.playContainer == null && (full || playSignal > 0)) {
            if (!awaitInlineLanding()) return@LaunchedEffect
            activity.ensurePlayContainer()
        }
    }

    // A2：Inline 内嵌模式——播放器顶到屏幕最上，内容区下移避开
    val inlineFullEnter = enteringFullscreen && vm.fullscreenOriginIsInline()
    val fullFromInline = vm.fullscreenOriginIsInline() && (enteringFullscreen || full || fullBox)
    val playerInline = playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Inline && !fullBox && !inTransition
    // 退出内嵌动画期间播放器仍在屏（沿 morph 曲线向上滑出），与上游 exitPlayerBox 一致
    val exitPlayerBox by androidx.compose.runtime.remember(playModeForEffect, fullBox, inTransition) {
        androidx.compose.runtime.derivedStateOf {
            playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Detail && !fullBox && !inTransition && morph.value > 0f
        }
    }
    val playerBoxActive = playerInline || exitPlayerBox || inlineFullEnter
    val inlineActive = playerBoxActive
    val statusTop = with(androidx.compose.ui.platform.LocalDensity.current) {
        WindowInsets.statusBarsIgnoringVisibility.getTop(this).toDp()
    }
    val inlinePlayerHeight = minOf(configuration.screenWidthDp, configuration.screenHeightDp).dp * 9f / 16f

    // 飞行海报起点（大 hero 图区）与终点（内嵌小海报）
    val morphSourceRect = androidx.compose.ui.unit.DpRect(
        androidx.compose.ui.unit.DpOffset(0.dp, 0.dp),
        androidx.compose.ui.unit.DpSize(
            configuration.screenWidthDp.dp,
            detailHeroImageHeight(configuration.screenHeightDp),
        ),
    )
    val morphTargetTop = with(LocalDensity.current) {
        ((statusTop + inlinePlayerHeight).roundToPx() + DetailInlineHeaderVerticalPadding.roundToPx()).toDp().value
    }
    val morphTargetRect = androidx.compose.ui.unit.DpRect(
        androidx.compose.ui.unit.DpOffset(DetailInlineHeaderHorizontalPadding, morphTargetTop.dp),
        androidx.compose.ui.unit.DpSize(DetailInlinePosterWidth, DetailInlinePosterHeight),
    )
    val morphImage = backdropSource
    val morphVisible by remember(playModeForEffect, morphImage) {
        androidx.compose.runtime.derivedStateOf {
            morphImage.isNotEmpty() && when (playModeForEffect) {
                com.github.avbox.osc.ui.DetailPlayMode.Inline -> true
                com.github.avbox.osc.ui.DetailPlayMode.Detail -> morph.value > 0f
                else -> false
            }
        }
    }

    LaunchedEffect(vm) {
        vm.playbackCommands.collect { command ->
            val c = activity.playContainer ?: return@collect
            when (command) {
                is PlaybackCommand.StopForContentSwitch -> c.stopForContentSwitch()
                is PlaybackCommand.StopForSourceSwitch -> c.stopForSourceSwitch(command.tip)
                is PlaybackCommand.ClearSourceSwitchTip -> c.clearSourceSwitchTip()
                is PlaybackCommand.SetEpisodeSheetOpen -> c.setEpisodeSheetOpen(command.open)
                is PlaybackCommand.SelectQuality -> c.selectQuality(command.position)
            }
        }
    }

    LaunchedEffect(playSignal) {
        if (playSignal > 0) activity.playCurrent()
    }

    var musicWatch by remember { mutableStateOf(false) }
    var musicArmed by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { musicWatch = true }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { musicWatch = false }
    LaunchedEffect(playSignal) {
        if (playSignal > 0) musicArmed = true
    }
    LaunchedEffect(musicWatch, musicArmed) {
        if (!musicWatch || !musicArmed) return@LaunchedEffect
        while (musicArmed) {
            snapshotFlow {
                activity.playContainer?.uiState()?.playState to UiSettingsState.config.musicAutoOpenPage
            }
                .filter { (_, enabled) -> enabled }
                .first { activity.musicPlaybackDetected() }
            if (activity.handOffToMusicPlayer()) {
                musicArmed = false
            } else {
                delay(300)
            }
        }
    }

    val detailSlowSpatialSpec = com.github.avbox.osc.ui.components.motionSlowSpatialSpec<Float>()
    val slideAnim = remember { Animatable(0f) }

    fun slideProgress(): Float = if (inTransition) slideAnim.value else if (full) 1f else 0f

    LaunchedEffect(enteringFullscreen, exitingFullscreen) {
        when {
            exitingFullscreen -> {
                com.github.avbox.osc.util.DiagLog.i("GEST", "slide exiting start")
                slideAnim.animateTo(0f, detailSlowSpatialSpec)
                try {
                    vm.onExitSlideFinished()
                    com.github.avbox.osc.util.DiagLog.i("GEST", "slide exiting finished")
                } finally {
                    activity.settleRotationAfterExit()
                }
            }

            enteringFullscreen -> {
                com.github.avbox.osc.util.DiagLog.i("GEST", "slide entering start")
                activity.settleRotationAfterExit()
                slideAnim.animateTo(1f, detailSlowSpatialSpec)
                vm.onEntrySlideFinished()
                com.github.avbox.osc.util.DiagLog.i("GEST", "slide entering finished")
            }
        }
    }

    // 看门狗：陀螺仪旋转/PiP 会打断滑入滑出动画，animateTo 被取消后
    // onEntrySlideFinished/onExitSlideFinished 不会执行，entering/exiting 永久卡 true，
    // inTransition=true → touchBlocked=true → 手势与控件全部失灵（跳过片头除外）。
    // 进入 transition 后 1.5s 仍未结束就强制复位，保证任何卡死都能自愈。
    LaunchedEffect(enteringFullscreen, exitingFullscreen) {
        if (!enteringFullscreen && !exitingFullscreen) return@LaunchedEffect
        kotlinx.coroutines.delay(1500)
        if (enteringFullscreen) {
            com.github.avbox.osc.util.DiagLog.i("GEST", "watchdog force entryFinished")
            vm.onEntrySlideFinished()
        } else if (exitingFullscreen) {
            com.github.avbox.osc.util.DiagLog.i("GEST", "watchdog force exitFinished")
            vm.onExitSlideFinished()
        }
    }

    LaunchedEffect(inTransition, container) {
        com.github.avbox.osc.util.DiagLog.i("GEST", "touchBlocked=$inTransition entering=$enteringFullscreen exiting=$exitingFullscreen")
        activity.setPlayerTouchBlocked(inTransition)
    }

    LaunchedEffect(full) {
        activity.applyFullscreen(full)
    }

    LaunchedEffect(Unit) {
        vm.toastEvent.collect { message ->
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(Unit) {
        vm.finishEvent.collect {
            activity.finish()
        }
    }

    val pageBackdrop = rememberLayerBackdrop(onDraw = { drawContent() })
    MaterialTheme(colorScheme = colorScheme) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { slideWidthPx = it.width.toFloat() }
                .background(MaterialTheme.colorScheme.surface),
        ) {
            if (flatHero) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.fillMaxSize().layerBackdrop(pageBackdrop)) {
                        val info = vm.vodInfo
                        if (info != null) {
                            DetailHeroPoster(
                                vm = vm,
                                title = info.name ?: "TVBox",
                                altTitle = info.en,
                                picture = info.pic,
                                year = info.year,
                                onImage = { image ->
                                    scope.launch {
                                        val seed = withContext(Dispatchers.Default) { ImagePalette.seedOf(image) }
                                        if (seed != null && backdropSeed == null) backdropSeed = seed
                                    }
                                },
                                onBackdropPic = { backdropPic = it },
                                paused = full,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Brush.verticalGradient(*FlatPageScrimStops)),
                        )
                    }
                    FlatScrollScrim(progress = { heroProgress })
                }
            } else {
                // 非 flat：封面背景也录进 pageBackdrop，详情卡片液态玻璃才有内容可采样
                Box(modifier = Modifier.fillMaxSize().layerBackdrop(pageBackdrop)) {
                    PosterBackdrop(
                        pic = backdropSource,
                        onImage = { image ->
                            scope.launch {
                                val seed = withContext(Dispatchers.Default) { ImagePalette.seedOf(image) }
                                if (seed != null && backdropSeed == null) backdropSeed = seed
                            }
                        },
                    )
                }
            }


            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .offset {
                        IntOffset((-slideProgress() * slideWidthPx * ContentSlideRatio).toInt(), 0)
                    },
            ) {
                if (!fullBox || exitingFullscreen) {
                    when (val state = pageState) {
                        is DetailViewModel.PageState.Loading -> {
                            // 转场动画(400ms)期间不显示转圈，让动画走完；
                            // 动画结束后若仍Loading则显示转圈，数据到了Ready自动填充。
                            var showSpinner by remember { mutableStateOf(false) }
                            LaunchedEffect(Unit) {
                                delay(420)
                                showSpinner = true
                            }
                            if (showSpinner) {
                                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    ContainedLoadingIndicator(Modifier.size(56.dp))
                                }
                            }
                        }

                        is DetailViewModel.PageState.Empty -> {
                            Column(modifier = Modifier.fillMaxSize()) {
                                LoadStateBox(
                                    state = LoadState.Empty,
                                    emptyText = state.msg ?: stringResource(R.string.detail_empty_source),
                                    errorText = "",
                                    retryText = "",
                                    modifier = Modifier.weight(1f),
                                )
                                SourceSection(vm, currentSourceName = null)
                            }
                        }

                        is DetailViewModel.PageState.Ready -> {
                            CompositionLocalProvider(
                                LocalTopBarGlassBackdrop provides pageBackdrop,
                                com.github.avbox.osc.ui.LocalDetailPlayProgress provides morphProgress,
                                com.github.avbox.osc.ui.LocalDetailHeroImage provides backdropSource,
                            ) {
                                DetailContent(
                                    activity = activity,
                                    vm = vm,
                                    listState = listState,
                                    onPosterPic = { backdropPic = it },
                                    onSeed = { argb -> if (argb != null) backdropSeed = argb },
                                    inlineTopInset = statusTop + inlinePlayerHeight,
                                )
                            }
                        }
                    }
                }
                if (!fullBox || exitingFullscreen) {
                    DetailTopScrim(
                        modifier = Modifier.align(Alignment.TopCenter),
                        alpha = if (flatHero) 1f else 1f - heroProgress,
                    )
                }
            }

            val playerContainer = container
            if (playerContainer != null) {
                if (inlineActive) {
                    // 内嵌播放器顶到屏幕最上，随 morph 从上方滑入（与海报飞行/头部收缩联动）
                    val inlineInsetPx = with(LocalDensity.current) { (inlinePlayerHeight + statusTop).toPx() }
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(inlinePlayerHeight + statusTop)
                            .offset {
                                val slide = com.github.avbox.osc.ui.inlineSettleProgress(morph.value)
                                IntOffset(0, -(inlineInsetPx * (1f - slide)).roundToInt())
                            }
                            .background(Color.Black),
                    ) {
                        com.github.avbox.osc.ui.components.RegisterOverlayBlurSuppression()
                        AndroidView(
                            factory = { playerContainer },
                            update = { playerContainer.hostResumedForLayout() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .offset {
                                IntOffset(((1f - slideProgress()) * slideWidthPx).toInt(), 0)
                            },
                    ) {
                        com.github.avbox.osc.ui.components.RegisterOverlayBlurSuppression()
                        AndroidView(
                            factory = { playerContainer },
                            update = { playerContainer.hostResumedForLayout() },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }

            container?.uiState()?.let { PlayerCastOverlay(it) }

            // morph 飞行海报叠加层
            if (morphVisible) {
                DetailMorphPoster(
                    progress = morphProgress,
                    source = morphSourceRect,
                    target = morphTargetRect,
                    imageUrl = morphImage,
                    entering = playModeForEffect == com.github.avbox.osc.ui.DetailPlayMode.Inline,
                )
            }

            if (inTransition) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitPointerEvent().changes.forEach { it.consume() }
                                }
                            }
                        },
                )
            }
        }

        EpisodeSheet(vm, slideFromEnd = fullBox && isLandscapeNow, showQuality = full)
        VodCardMenu(vodMenu) { menuContext.jumpToSearch(it) }
    }
}

@Composable
private fun PlayerCastOverlay(state: PlayerUiState) {
    state.castSheet?.let { sheet ->
        CastSheet(sheet) { state.dismissCastSheet() }
    }
}

@Composable
private fun FlatScrollScrim(progress: () -> Float) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Color.Black.copy(
                    alpha = FlatScrollScrimAlpha * progress().coerceIn(0f, 1f),
                ),
            ),
    )
}
/** morph 飞行海报：从大 hero 位置连续飞到内嵌小海报位置（上游 DetailMorphPoster） */
@Composable
private fun DetailMorphPoster(
    progress: () -> Float,
    source: androidx.compose.ui.unit.DpRect,
    target: androidx.compose.ui.unit.DpRect,
    imageUrl: String,
    entering: Boolean,
) {
    val context = coil3.compose.LocalPlatformContext.current
    val density = LocalDensity.current
    val sourceWidthPx = with(density) { source.w.roundToPx() }
    val sourceHeightPx = with(density) { source.h.roundToPx() }
    val heroRequest = remember(context, imageUrl, sourceWidthPx, sourceHeightPx) {
        coil3.request.ImageRequest.Builder(context)
            .data(imageUrl)
            .size(sourceWidthPx, sourceHeightPx)
            .transitionFactory(coil3.transition.Transition.Factory.NONE)
            .build()
    }

    Box(
        modifier = Modifier
            .layout { measurable, constraints ->
                val p = com.github.avbox.osc.ui.inlineSettleProgress(progress())
                val widthPx = lerpFloat(source.w.value, target.w.value, p).dp.roundToPx()
                val heightPx = lerpFloat(source.h.value, target.h.value, p).dp.roundToPx()
                val leftPx = lerpFloat(source.left.value, target.left.value, p).dp.roundToPx()
                val topPx = lerpFloat(source.top.value, target.top.value, p).dp.roundToPx()
                val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(widthPx, heightPx))
                val nodeWidth = if (constraints.maxWidth == androidx.compose.ui.unit.Constraints.Infinity) widthPx else constraints.maxWidth
                val nodeHeight = if (constraints.maxHeight == androidx.compose.ui.unit.Constraints.Infinity) heightPx else constraints.maxHeight
                layout(nodeWidth, nodeHeight) {
                    placeable.place(leftPx, topPx)
                }
            }
            .graphicsLayer {
                val p = progress().coerceIn(0f, 1f)
                // 上游原逻辑：进入(entering)全程不透明；退出时 p/0.12 快速淡出交接给 hero
                alpha = when {
                    p >= com.github.avbox.osc.ui.DetailInlineSettleProgress -> 0f
                    entering -> 1f
                    else -> (p / com.github.avbox.osc.ui.DetailHeroImageRetireProgress).coerceIn(0f, 1f)
                }
                clip = true
                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp * com.github.avbox.osc.ui.inlineSettleProgress(p))
                compositingStrategy = if (p < com.github.avbox.osc.ui.DetailHeroFadeOutProgress) {
                    androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                } else {
                    androidx.compose.ui.graphics.CompositingStrategy.Auto
                }
            }
            .drawWithContent {
                drawContent()
                val fade = (1f - progress() / com.github.avbox.osc.ui.DetailHeroFadeOutProgress).coerceIn(0f, 1f)
                if (fade > 0f) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            *DetailHeroFadeStops
                                .map { (position, value) -> position to Color.White.copy(alpha = 1f - value) }
                                .toTypedArray(),
                        ),
                        alpha = fade,
                        blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                    )
                }
            },
    ) {
        coil3.compose.AsyncImage(
            model = heroRequest,
            contentDescription = null,
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private val androidx.compose.ui.unit.DpRect.w: androidx.compose.ui.unit.Dp
    get() = right - left
private val androidx.compose.ui.unit.DpRect.h: androidx.compose.ui.unit.Dp
    get() = bottom - top

private fun lerpFloat(start: Float, stop: Float, fraction: Float): Float =
    start + (stop - start) * fraction