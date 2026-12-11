package com.github.avbox.osc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import kotlin.math.roundToInt
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.github.avbox.osc.R
import com.github.avbox.osc.bean.VodInfo
import com.github.avbox.osc.api.ApiConfig
import com.github.avbox.osc.data.FollowDays
import com.github.avbox.osc.ui.components.FollowReminderSheet

internal val HeroScrollFadeDistance = 300.dp

// ===== morph 飞行海报动画（上游移植）=====
val DetailInlineHeaderHorizontalPadding = 16.dp
val DetailInlineHeaderVerticalPadding = 12.dp
val DetailInlinePosterWidth = 96.dp
val DetailInlinePosterHeight = 144.dp

/** 播放器滑入、头部收缩、飞行海报落位共用归一终点：三者同刻停止 */
const val DetailInlineSettleProgress = 0.92f
const val DetailHeroFadeOutProgress = 0.5f
const val DetailHeroImageRetireProgress = 0.12f
private const val DetailHiddenOffsetPx = -20_000
private const val DetailInlineMotionEdgeFraction = 0.1f

fun inlineSettleProgress(progress: Float): Float {
    val t = ((progress - DetailHeroImageRetireProgress) /
        (DetailInlineSettleProgress - DetailHeroImageRetireProgress)).coerceIn(0f, 1f)
    return when {
        t < DetailInlineMotionEdgeFraction -> {
            val u = t / DetailInlineMotionEdgeFraction
            DetailInlineMotionEdgeFraction * u * u * (2f - u)
        }
        t > 1f - DetailInlineMotionEdgeFraction -> {
            val u = (1f - t) / DetailInlineMotionEdgeFraction
            1f - DetailInlineMotionEdgeFraction * u * u * (2f - u)
        }
        else -> t
    }
}

val LocalDetailPlayProgress = androidx.compose.runtime.staticCompositionLocalOf<() -> Float> { { 0f } }
val LocalDetailHeroImage = androidx.compose.runtime.staticCompositionLocalOf { "" }


internal fun heroScrollProgress(firstVisibleIndex: Int, firstVisibleOffset: Int, referencePx: Int): Float = when {
    firstVisibleIndex > 0 -> 1f
    firstVisibleIndex < 0 -> 0f
    referencePx <= 0 -> 0f
    else -> (firstVisibleOffset.toFloat() / referencePx).coerceIn(0f, 1f)
}

@Composable
internal fun DetailContent(
    activity: DetailActivity,
    vm: DetailViewModel,
    listState: LazyListState,
    onPosterPic: (String) -> Unit,
    onSeed: (Int?) -> Unit,
    inlineTopInset: androidx.compose.ui.unit.Dp = 0.dp,
) {
    val vodUi by vm.vodUi.collectAsState()
    val info = vodUi?.info ?: return

    // morph 飞行海报：进度由 DetailScreen 通过 LocalDetailPlayProgress 下发
    val progress = LocalDetailPlayProgress.current
    var heroHeightPx by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    var inlineHeightPx by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val heroActive by remember { androidx.compose.runtime.derivedStateOf { progress() < DetailHeroFadeOutProgress } }
    val inlinePosterVisible by remember { androidx.compose.runtime.derivedStateOf { progress() >= DetailInlineSettleProgress } }

    val flags = info.seriesFlags.orEmpty()
    val currentFlag = info.playFlag
    val episodes = info.seriesMap?.get(currentFlag).orEmpty()
    val playIndex = info.playIndex
    val collected by vm.collected.collectAsState()
    val followRecord by vm.follow.collectAsState()
    val description = remember(info.des) { removeHtmlTag(info.des) }
    var followScheduleOpen by rememberSaveable { mutableStateOf(false) }

    val currentSource = ApiConfig.get().getSource(vm.firstsourceKey)
    val displaySourceName = currentSource?.name ?: vm.firstsourceKey
    val heroRollPaused by vm.fullScreen.collectAsState()
    val playModeNow by vm.playMode.collectAsState()

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 32.dp),
    ) {
        item(key = "hero") {
            // morph：头部高度随 progress 从大 hero 收缩到内嵌紧凑头，
            // DetailHero 淡出、DetailInlineHeader 淡入，飞行海报在 DetailScreen 层叠加。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clipToBounds()
                    .headerMorphHeight(progress, inlineTopInset, { heroHeightPx }, { inlineHeightPx }),
            ) {
                DetailHero(
                    title = info.name ?: "TVBox",
                    altTitle = info.en,
                    picture = info.pic,
                    year = info.year,
                    area = info.area,
                    type = info.type,
                    note = info.note,
                    description = description,
                    collected = collected,
                    followed = followRecord != null,
                    onPosterPic = onPosterPic,
                    onSeed = onSeed,
                    onBack = { activity.onBackPressedDispatcher.onBackPressed() },
                    onPlay = { vm.onPlayRequested(DetailPlaybackEntry.PlayCapsule) },
                    onMusic = { activity.openMusicPlayer() },
                    onCast = { activity.openCast() },
                    onCollect = { vm.toggleCollect() },
                    onFollow = { followScheduleOpen = true },
                    vm = vm,
                    rollPaused = heroRollPaused || playModeNow == DetailPlayMode.Inline,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset {
                            if (heroActive) IntOffset.Zero else IntOffset(0, DetailHiddenOffsetPx)
                        }
                        .onSizeChanged {
                            if (it.height > 0 && (progress() == 0f || progress() >= 1f || heroHeightPx == 0)) {
                                heroHeightPx = it.height
                            }
                        }
                        .graphicsLayer {
                            alpha = (1f - progress() / DetailHeroFadeOutProgress).coerceIn(0f, 1f)
                        }
                        .drawWithContent {
                            if (progress() < DetailHeroFadeOutProgress) drawContent()
                        },
                )
                DetailInlineHeader(
                    info = info,
                    description = description,
                    collected = collected,
                    followed = followRecord != null,
                    onCollect = { vm.toggleCollect() },
                    onMusic = { activity.openMusicPlayer() },
                    onCast = { activity.openCast() },
                    onFollow = { followScheduleOpen = true },
                    posterUrl = LocalDetailHeroImage.current,
                    posterAlpha = if (inlinePosterVisible) 1f else 0f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .offset {
                            val base = inlineTopInset.toPx().roundToInt()
                            IntOffset(0, if (heroActive) base + DetailHiddenOffsetPx else base)
                        }
                        .onSizeChanged { inlineHeightPx = it.height }
                        .graphicsLayer {
                            alpha = ((progress() - DetailHeroFadeOutProgress) /
                                (DetailInlineSettleProgress - DetailHeroFadeOutProgress)).coerceIn(0f, 1f)
                        }
                        .drawWithContent {
                            if (progress() > DetailHeroFadeOutProgress) drawContent()
                        },
                )
            }
        }

        if (episodes.isNotEmpty()) {
            item(key = "episodes") {
                EpisodeRow(vm, info, episodes, playIndex, currentFlag)
            }
        }

        // 类型紧跟更新集数下一行（上游布局）：不再沉底到演员阵容之后
        item(key = "tmdb_genres") {
            TmdbGenreSection(vm, info.name, info.en, info.year, fallbackType = info.type)
        }

        if (flags.isNotEmpty()) {
            item(key = "flags") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    ) {
                        SectionTitleIcon(painterResource(R.drawable.ic_detail_line))
                        Text(
                            text = stringResource(R.string.detail_line),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(start = 8.dp),
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = stringResource(R.string.detail_source, displaySourceName),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(start = 12.dp)
                                .widthIn(max = 180.dp),
                        )
                    }
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(flags, key = { i, f -> "${i}_${f.name}" }) { _, flag ->
                            LineCard(
                                name = flag.name ?: "",
                                count = info.seriesMap?.get(flag.name)?.size ?: 0,
                                selected = flag.name == currentFlag,
                                onClick = { vm.onFlagClick(flag.name ?: "") },
                            )
                        }
                    }
                }
            }
        }

        item(key = "sources") {
            SourceSection(vm, currentSourceName = displaySourceName)
        }

        item(key = "tmdb_info") {
            TmdbCastSection(vm, info.name, info.en, info.year)
        }
    }

    if (followScheduleOpen) {
        FollowReminderSheet(
            initialDays = followRecord?.let { FollowDays.decode(it.updateDays) }?.takeIf { it.isNotEmpty() }
                ?: setOf(0),
            initialHour = followRecord?.updateHour ?: 21,
            onDismissRequest = { followScheduleOpen = false },
            onSave = { days, hour -> vm.saveFollow(days, hour) },
        )
    }
}

@Composable
private fun LineCard(
    name: String,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
) {
    DetailItemCard(
        selected = selected,
        onClick = onClick,
        modifier = Modifier.width(DetailItemWidth),
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = stringResource(R.string.detail_line_video_count, count),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}
/**
 * A2 内嵌播放紧凑头部（上游 DetailInlineHeader 移植）：
 * 小海报左 + 标题/meta/简介右 + 按钮排。播放器在顶部承载时替代大 hero。
 */
@Composable
private fun DetailInlineHeader(
    info: VodInfo,
    description: String?,
    collected: Boolean,
    followed: Boolean,
    onCollect: () -> Unit,
    onMusic: () -> Unit,
    onCast: () -> Unit,
    onFollow: () -> Unit,
    posterUrl: String = "",
    posterAlpha: Float = 1f,
    modifier: Modifier = Modifier,
) {
    val meta = listOfNotNull(
        info.note?.trim().takeIf { !it.isNullOrEmpty() },
        info.year.takeIf { it > 0 }?.toString(),
        info.area?.trim().takeIf { !it.isNullOrEmpty() },
    ).joinToString(" · ")
    val posterShape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.Top) {
            com.github.avbox.osc.ui.components.VodPoster(
                name = info.name,
                pic = posterUrl.ifEmpty { info.pic },
                year = info.year,
                altName = info.en,
                size = com.github.avbox.osc.ui.components.PosterSize.THUMB,
                modifier = Modifier
                    .width(96.dp)
                    .height(144.dp)
                    .graphicsLayer { alpha = posterAlpha }
                    .shadow(2.dp, posterShape)
                    .clip(posterShape),
            )
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = info.name ?: "TVBox",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (meta.isNotEmpty()) {
                    Text(
                        text = meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                if (!description.isNullOrEmpty()) {
                    Text(
                        text = description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        }
        DetailActionRow(
            collected = collected,
            followed = followed,
            onCollect = onCollect,
            onMusic = onMusic,
            onCast = onCast,
            onFollow = onFollow,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}/** morph：头部高度随进度从大 hero 收缩到内嵌紧凑头（上游 headerMorphHeight） */
private fun Modifier.headerMorphHeight(
    progress: () -> Float,
    inset: androidx.compose.ui.unit.Dp,
    heroHeightPx: () -> Int,
    inlineHeightPx: () -> Int,
): Modifier = this.layout { measurable, constraints ->
    val settle = inlineSettleProgress(progress())
    val childConstraints = androidx.compose.ui.unit.Constraints(
        minWidth = 0,
        maxWidth = constraints.maxWidth,
        minHeight = 0,
        maxHeight = androidx.compose.ui.unit.Constraints.Infinity,
    )
    val natural = measurable.measure(childConstraints)
    val insetPx = inset.toPx() * settle
    val from = heroHeightPx().takeIf { it > 0 } ?: natural.height
    val to = inlineHeightPx().takeIf { it > 0 } ?: natural.height
    val height = when {
        settle <= 0f -> natural.height
        settle >= 1f -> (inset.toPx() + to).roundToInt()
        else -> (insetPx + from + (to - from) * settle).roundToInt()
    }.coerceAtLeast(0)
    val width = if (constraints.maxWidth == androidx.compose.ui.unit.Constraints.Infinity) natural.width else constraints.maxWidth
    layout(width, height) {
        natural.place(0, 0)
    }
}