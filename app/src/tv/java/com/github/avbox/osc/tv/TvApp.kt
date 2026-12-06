package com.github.avbox.osc.tv

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.github.avbox.osc.R
import com.github.avbox.osc.api.AppBootstrap
import com.github.avbox.osc.ui.LivePlayActivity
import com.github.avbox.osc.ui.page.HomePage
import com.github.avbox.osc.ui.page.HomeViewModel

/**
 * TV 版主框架。
 * 顶栏 = 手机版底部导航搬过来的图标 tab（首页/搜索/历史/收藏/设置）+ 直播入口，
 * 遥控器左右键切换、OK 键确认；触屏也可直接点。
 * 首页使用 TV 独立实现（TvHomePage），不改动手机版 HomePage。
 */
private enum class TvTab(val label: String, val iconRes: Int, val vector: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    HOME("首页", R.drawable.ic_tab_home),
    SEARCH("搜索", 0, Icons.Filled.Search),
    HISTORY("历史", R.drawable.ic_tab_history),
    FAVORITE("收藏", R.drawable.ic_tab_collect),
    SETTINGS("设置", R.drawable.ic_tab_mine),
}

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
        // 顶栏（手机版底部导航搬过来：图标 + 选中文字）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .background(MaterialTheme.colorScheme.surface)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            tabs.forEachIndexed { index, tab ->
                TvNavItem(
                    label = tab.label,
                    iconRes = tab.iconRes,
                    vector = tab.vector,
                    selected = index == tabIndex,
                    requester = tabRequesters[index],
                    onClick = { tabIndex = index },
                    modifier = Modifier.weight(1f),
                )
            }
            // 直播入口（手机版底部导航中间那颗）
            TvNavItem(
                label = "直播",
                iconRes = R.drawable.ic_live_fab,
                selected = false,
                requester = remember { FocusRequester() },
                onClick = { context.startActivity(Intent(context, LivePlayActivity::class.java)) },
                modifier = Modifier.weight(1f),
            )
        }

        // 内容区
        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (tabs[tabIndex]) {
                TvTab.HOME -> HomePage(homeViewModel, PaddingValues(0.dp))
                TvTab.SEARCH -> TvSearchPage(onPlay = { tabIndex = 0 })
                TvTab.HISTORY -> TvLibraryPage(history = true, onOpen = { tabIndex = 0 })
                TvTab.FAVORITE -> TvLibraryPage(history = false, onOpen = { tabIndex = 0 })
                TvTab.SETTINGS -> TvSettingsPage()
            }
        }
    }
}

/** tab 条左右键切换 */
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

/** 图标式导航项（对应手机版 ShortNavigationBarItem 的观感） */
@Composable
private fun TvNavItem(
    label: String,
    iconRes: Int,
    vector: androidx.compose.ui.graphics.vector.ImageVector? = null,
    selected: Boolean,
    requester: FocusRequester,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var focused by remember { mutableIntStateOf(0) }
    val active = selected || focused == 1
    val tint = if (active) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
    Column(
        modifier = modifier
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .focusRequester(requester)
            .clickable(onClick = onClick)
            .onFocusChanged { focused = if (it.isFocused) 1 else 0 }
            .onKeyEvent { ev ->
                if (ev.type == KeyEventType.KeyDown && ev.key == Key.Enter) {
                    onClick(); true
                } else false
            }
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (vector != null) {
            Icon(
                imageVector = vector,
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        } else {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = label,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        Text(
            text = label,
            fontSize = 12.sp,
            color = tint,
        )
    }
}
