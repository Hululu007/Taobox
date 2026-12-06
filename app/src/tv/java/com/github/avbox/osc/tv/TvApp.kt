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

import com.github.avbox.osc.ui.page.HomeViewModel
import com.github.avbox.osc.ui.page.OfflinePage
import com.github.avbox.osc.ui.page.OfflinePlayer

/**
 * TV 版主框架。
 * 顶栏 = 手机版底部导航搬过来的图标 tab（首页/搜索/历史/收藏/设置）+ 直播入口，
 * 遥控器左右键切换、OK 键确认；触屏也可直接点。
 * 首页使用 TV 独立实现（TvHomePage），不改动手机版 HomePage。
 */
/**
 * TV 顶栏 = 手机版底部导航搬过来：首页 / 缓存 / 设置，中間插直播按钮。
 * 顺序与手机版一致（live 插在第 tabCount/2 位置）。
 */
private enum class TvTab(val label: String, val iconRes: Int) {
    HOME("首页", R.drawable.ic_tab_home),
    OFFLINE("缓存", R.drawable.ic_tab_offline),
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
    val liveRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { tabRequesters[0].requestFocus() } }

    // 顶栏 slot：手机版逻辑（3 tab + 1 直播按钮 = 4 个 slot，直播在 index 1）
    val slotCount = tabs.size + 1

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.background)
            .onKeyEvent { ev -> handleNavKeys(ev, slotCount, { tabIndex }, { tabIndex = it }) }
    ) {        // 顶栏 = 手机版底部导航搬过来（首页 / 缓存 / 设置 + 中间直播）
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
                    selected = index == tabIndex,
                    requester = tabRequesters[index],
                    onClick = { tabIndex = index },
                    modifier = Modifier.weight(1f),
                )
                // 顺序：首页 / 直播 / 缓存 / 设置（直播插在首页之后）
                if (index == 0) {
                    TvNavItem(
                        label = "直播",
                        iconRes = R.drawable.ic_live_fab,
                        selected = false,
                        requester = liveRequester,
                        onClick = { context.startActivity(Intent(context, LivePlayActivity::class.java)) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // 内容区
        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (tabs[tabIndex]) {
                TvTab.HOME -> TvHomePage(homeViewModel, PaddingValues(0.dp))
                TvTab.OFFLINE -> OfflinePage(PaddingValues(0.dp)) { ep ->
                    OfflinePlayer.play(context, ep)
                }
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
        Icon(
            painter = painterResource(iconRes),
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(24.dp),
        )
        Text(
            text = label,
            fontSize = 12.sp,
            color = tint,
        )
    }
}
