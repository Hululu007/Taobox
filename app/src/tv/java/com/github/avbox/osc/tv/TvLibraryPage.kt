package com.github.avbox.osc.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.github.avbox.osc.bean.Movie
import com.github.avbox.osc.data.AppGraph

private data class TvItem(val id: String, val name: String, val pic: String, val sourceKey: String)

/**
 * TV 历史/收藏页。历史用 observeVodRecords（已按剧名去重），收藏用 observeAll。
 * 点条目进 DetailActivity 播放（复用现有播放内核）。
 */
@Composable
fun TvLibraryPage(history: Boolean, onOpen: () -> Unit) {
    val context = LocalContext.current
    val items: List<TvItem> = if (history) {
        val flow = remember { AppGraph.historyRepository.observeVodRecords(null, 300) }
        val records by flow.collectAsState(initial = emptyList())
        records.map { TvItem(it.id.orEmpty(), it.name.orEmpty(), it.pic.orEmpty(), it.sourceKey.orEmpty()) }
    } else {
        val flow = remember { AppGraph.collectRepository.observeAll() }
        val collects by flow.collectAsState(initial = emptyList())
        collects.map { TvItem(it.vodId.orEmpty(), it.name.orEmpty(), it.pic.orEmpty(), it.sourceKey.orEmpty()) }
    }

    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(if (history) "暂无历史" else "暂无收藏", color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), fontSize = 20.sp)
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        contentPadding = PaddingValues(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        items(items, key = { it.sourceKey + it.id }) { item ->
            val open = {
                val video = Movie.Video().apply {
                    id = item.id
                    name = item.name
                    pic = item.pic
                }
                openDetail(context, video, item.sourceKey)
                onOpen()
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(120.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .clickable(onClick = open)
                    .focusable(true)
                    .onKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                            open(); true
                        } else false
                    }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    model = item.pic,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.width(70.dp).height(100.dp).clip(RoundedCornerShape(8.dp)),
                )
                Text(
                    text = item.name,
                    fontSize = 18.sp,
                    modifier = Modifier.padding(horizontal = 16.dp).weight(1f),
                )
            }
        }
    }
}
