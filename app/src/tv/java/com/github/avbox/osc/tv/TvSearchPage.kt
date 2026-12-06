package com.github.avbox.osc.tv

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import com.github.avbox.osc.bean.Movie
import com.github.avbox.osc.ui.DetailActivity
import com.github.avbox.osc.ui.SearchViewModel

/** TV 精简搜索页：遥控器输入关键词 → 搜索 → 海报列表 → 进详情播放。 */
@Composable
fun TvSearchPage(onPlay: () -> Unit) {
    val context = LocalContext.current
    val vm: SearchViewModel = viewModel()
    val results by vm.results.collectAsState()
    var keyword by remember { mutableStateOf("") }

    Column(modifier = Modifier.fillMaxSize().padding(24.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = keyword,
                onValueChange = { keyword = it },
                label = { Text("输入片名搜索") },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .height(64.dp)
                    .onKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter && keyword.isNotBlank()) {
                            vm.search(keyword.trim()); true
                        } else false
                    },
            )
            TextButton(
                onClick = { if (keyword.isNotBlank()) vm.search(keyword.trim()) },
                modifier = Modifier.height(56.dp),
            ) { Text("搜索", fontSize = 18.sp) }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(top = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            results.forEach { sr ->
                if (sr.videos.isNotEmpty()) {
                    item(key = "h_${sr.sourceKey}") {
                        Text(
                            text = sr.sourceName,
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 18.sp,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    items(sr.videos, key = { "${sr.sourceKey}_${it.id}" }) { video ->
                        TvVideoRow(video, sr.sourceKey) {
                            openDetail(context, video, sr.sourceKey); onPlay()
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TvVideoRow(video: Movie.Video, sourceKey: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(96.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(2.dp, Color.Transparent, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .focusable(true)
            .onKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                    onClick(); true
                } else false
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = video.pic,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.width(64.dp).height(90.dp).clip(RoundedCornerShape(8.dp)),
        )
        Column(modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(text = video.name.orEmpty(), fontSize = 18.sp, maxLines = 1)
            Text(
                text = listOfNotNull(video.year.takeIf { it > 0 }?.toString(), video.type).joinToString(" · "),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
    }
}

/** 打开详情页播放（复用现有 DetailActivity，弹幕/换线/全屏全复用） */
internal fun openDetail(context: android.content.Context, video: Movie.Video, sourceKey: String) {
    val intent = Intent(context, DetailActivity::class.java).apply {
        putExtra("id", video.id)
        putExtra("sourceKey", sourceKey)
        putExtra("title", video.name)
        putExtra("pic", video.pic)
    }
    context.startActivity(intent)
}