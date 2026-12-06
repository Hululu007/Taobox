package com.github.avbox.osc.tv

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.avbox.osc.R
import com.github.avbox.osc.ui.components.HeroSpotlight
import com.github.avbox.osc.ui.components.VodPoster
import com.github.avbox.osc.ui.page.HomeViewModel
import com.github.avbox.osc.ui.page.dispatchVodCardClick

/**
 * TV 版首页（独立实现，不改手机版 HomePage）。
 * 照抄手机版首页结构：源胶囊（TV 只留三点）/ 轮播大图 / 分类 chips / 推荐网格。
 * 点海报走标准分发（进详情页播放），弹幕/换线/换源全部复用手机版内核。
 */
@Composable
fun TvHomePage(vm: HomeViewModel = viewModel(), contentPadding: PaddingValues = PaddingValues(0.dp)) {
    val context = LocalContext.current
    val currentSource by vm.currentSource.collectAsStateWithLifecycle()
    val sources by vm.sources.collectAsStateWithLifecycle()
    val rec by vm.rec.collectAsStateWithLifecycle()
    val sorts by vm.sorts.collectAsStateWithLifecycle()

    var backdropSeed by remember { mutableStateOf<Int?>(null) }
    var backdropPic by remember { mutableStateOf("") }
    var showSourceSheet by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // 顶部胶囊行：左侧源胶囊（TV 只留三点）+ 右侧三点设置
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            // 源选择（当前源名）
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .clickable { showSourceSheet = true }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = currentSource?.name ?: "",
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.width(120.dp),
                )
                Text("  ▾", fontSize = 12.sp)
            }
            // 右侧：搜索 / 记录 / 三点设置
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { context.startActivity(Intent(context, TvSearchActivity::class.java)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = stringResource(R.string.common_search),
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .padding(start = 6.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { context.startActivity(Intent(context, TvRecordsActivity::class.java)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_tab_records),
                        contentDescription = stringResource(R.string.tab_records),
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .padding(start = 6.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { context.startActivity(Intent(context, TvConfigManageActivity::class.java)) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("⋮", fontSize = 18.sp)
                }
            }
        }

        LazyColumn(
            state = rememberLazyListState(),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {            item(key = "hero") {
                if (rec.videos.isNotEmpty()) {
                    HeroSpotlight(
                        videos = rec.videos.take(HomeViewModel.HERO_VIDEO_COUNT),
                        backdropColor = MaterialTheme.colorScheme.surfaceContainer,
                        onBackdropSeed = { backdropSeed = it },
                        onPosterPic = { backdropPic = it },
                        onCardClick = { video -> context.dispatchVodCardClick(video, onAction = { vm.handleAction(it) }) },
                        fadeToBackdrop = true,
                    )
                } else {
                    Box(modifier = Modifier.fillMaxWidth().height(180.dp))
                }
            }
            item(key = "cats") {
                LazyRow(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(sorts, key = { it.id ?: it.name ?: "" }) { sort ->
                        TvChip(text = sort.name ?: "", onClick = { vm.ensureLoaded(sort.id ?: "") })
                    }
                }
            }
            item(key = "rec") {
                Text(
                    text = stringResource(R.string.home_recommend),
                    fontSize = 18.sp,
                    modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                )
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 110.dp),
                    modifier = Modifier.fillMaxWidth().height(2400.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(rec.videos.drop(HomeViewModel.HERO_VIDEO_COUNT), key = { it.id ?: it.name ?: "" }) { video ->
                        Column {
                            VodPoster(
                                name = video.name,
                                pic = video.pic,
                                size = com.github.avbox.osc.ui.components.PosterSize.THUMB,
                                year = video.year,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { context.dispatchVodCardClick(video, onAction = { vm.handleAction(it) }) },
                            )
                            Text(
                                text = video.name ?: "",
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        // 源选择弹层
        if (showSourceSheet && sources.isNotEmpty()) {
            TvSourceSheet(
                sources = sources,
                currentName = currentSource?.name,
                onPick = { bean ->
                    vm.switchSource(bean)
                    showSourceSheet = false
                },
                onDismiss = { showSourceSheet = false },
            )
        }
    }
}

/** TV 分类胶囊 */
@Composable
private fun TvChip(text: String, onClick: () -> Unit) {
    Text(
        text = text,
        fontSize = 14.sp,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

/** TV 源选择弹层（点击列表项切换订阅源） */
@Composable
private fun TvSourceSheet(
    sources: List<com.github.avbox.osc.bean.SourceBean>,
    currentName: String?,
    onPick: (com.github.avbox.osc.bean.SourceBean) -> Unit,
    onDismiss: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.45f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .width(420.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(12.dp),
        ) {
            Text(
                text = "切换订阅源",
                fontSize = 16.sp,
                modifier = Modifier.padding(8.dp),
            )
            LazyColumn(modifier = Modifier.fillMaxWidth().height(420.dp)) {
                items(sources, key = { it.name ?: it.key ?: "" }) { bean ->
                    val selected = bean.name == currentName
                    Text(
                        text = bean.name ?: "",
                        fontSize = 14.sp,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                            .clickable { onPick(bean) }
                            .padding(horizontal = 12.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}
