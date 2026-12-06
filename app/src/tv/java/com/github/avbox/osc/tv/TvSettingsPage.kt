package com.github.avbox.osc.tv

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.github.avbox.osc.ui.ConfigManageActivity
import com.github.avbox.osc.ui.PlaySettingsActivity
import com.github.avbox.osc.ui.PreferenceSettingsActivity
import com.github.avbox.osc.ui.ThemeSettingsActivity

/** TV 精简设置页：复用现有设置 Activity（配置源/播放/偏好/主题）。 */
@Composable
fun TvSettingsPage() {
    val context = LocalContext.current
    val items = listOf(
        "订阅源管理" to ConfigManageActivity::class.java,
        "播放设置" to PlaySettingsActivity::class.java,
        "偏好设置" to PreferenceSettingsActivity::class.java,
        "主题设置" to ThemeSettingsActivity::class.java,
    )
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("设置", fontSize = 26.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(bottom = 8.dp))
        // 横屏 2 列网格：四项两行放下，遥控上下左右/触屏点击均可
        items.chunked(2).forEach { rowItems ->
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                rowItems.forEach { (label, cls) ->
                    val open = { context.startActivity(Intent(context, cls)) }
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 64.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(MaterialTheme.colorScheme.surface)
                            .clickable(onClick = open)
                            .focusable(true)
                            .onKeyEvent { ev ->
                                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                                    open(); true
                                } else false
                            }
                            .padding(horizontal = 24.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(label, fontSize = 20.sp)
                    }
                }
                // 补齐空位保持列宽一致
                if (rowItems.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}
