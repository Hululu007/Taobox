package com.github.avbox.osc.tv

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.avbox.osc.api.AppBootstrap
import com.github.avbox.osc.ui.page.HomePage
import com.github.avbox.osc.ui.page.HomeViewModel

private enum class TvTab(val label: String) {
    HOME("首页"), SEARCH("搜索"), HISTORY("历史"), FAVORITE("收藏"), SETTINGS("设置")
}

/**
 * 电视版主框架：
 * - 顶部 tab 条（首页/搜索/历史/收藏/设置），遥控器左右键切换
 * - 首页复用现有 HomePage（横屏自适应，点海报进 DetailActivity 播放，弹幕/换线全复用）
 * - 搜索/历史/收藏/设置为 TV 精简实现
 */
@Composable
fun TvApp(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var tabIndex by remember { mutableIntStateOf(0) }
    val tabs = TvTab.entries
    val homeViewModel: HomeViewModel = viewModel()

    LaunchedEffect(Unit) { AppBootstrap.start() }

    // 返回键：非首页回首页，首页提示再按退出
    var backPressed by remember { mutableIntStateOf(0) }
    BackHandler {
        if (tabIndex != 0) {
            tabIndex = 0
        } else {
            backPressed++
            if (backPressed >= 2) (context as? android.app.Activity)?.finish()
            else Toast.makeText(context, "再按一次退出", Toast.LENGTH_SHORT).show()
        }
    }
    LaunchedEffect(tabIndex) { backPressed = 0 }

    // tab 焦点请求器，进入时聚焦首页
    val tabRequesters = remember { List(tabs.size) { FocusRequester() } }
    LaunchedEffect(Unit) { runCatching { tabRequesters[0].requestFocus() } }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .onKeyEvent { ev -> handleNavKeys(ev, tabs.size, { tabIndex }, { tabIndex = it }) }
    ) {
        // 顶部 tab 条
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEachIndexed { index, tab ->
                TvTabChip(
                    label = tab.label,
                    selected = index == tabIndex,
                    requester = tabRequesters[index],
                    onClick = { tabIndex = index },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 内容区
        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (tabs[tabIndex]) {
                TvTab.HOME -> HomePage(homeViewModel, PaddingValues(0.dp), compactActions = true)
                TvTab.SEARCH -> TvSearchPage(onPlay = { tabIndex = 0 })
                TvTab.HISTORY -> TvLibraryPage(history = true, onOpen = { tabIndex = 0 })
                TvTab.FAVORITE -> TvLibraryPage(history = false, onOpen = { tabIndex = 0 })
                TvTab.SETTINGS -> TvSettingsPage()
            }
        }
    }
}

/** tab 条左右键切换 + 确认键选中 */
private fun handleNavKeys(
    ev: KeyEvent,
    size: Int,
    getIndex: () -> Int,
    setIndex: (Int) -> Unit,
): Boolean {
    if (ev.type != KeyEventType.KeyDown) return false
    return when (ev.key) {
        Key.DirectionLeft -> {
            setIndex((getIndex() - 1 + size) % size); true
        }
        Key.DirectionRight -> {
            setIndex((getIndex() + 1) % size); true
        }
        else -> false
    }
}

@Composable
private fun TvTabChip(
    label: String,
    selected: Boolean,
    requester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableIntStateOf(0) }
    Text(
        text = label,
        color = if (selected || focused == 1) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        fontSize = 18.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        modifier = modifier
            .padding(horizontal = 8.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
            )
            .focusRequester(requester)
            .clickable(onClick = onClick)
            .onFocusChanged { focused = if (it.isFocused) 1 else 0 }
            .onKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                    onClick(); true
                } else false
            },
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}
