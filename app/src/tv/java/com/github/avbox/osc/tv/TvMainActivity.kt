package com.github.avbox.osc.tv

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.github.avbox.osc.base.BaseActivity
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/**
 * 电视版独立入口。浏览页（首页/搜索/历史/收藏/设置）在此 Compose 承载，
 * 播放走 startActivity(DetailActivity) 复用现有播放内核（源解析/换线/弹幕全复用）。
 * 手机版 MainActivity 完全不动。
 */
class TvMainActivity : BaseActivity() {

    override fun shouldRefreshAutoSize(): Boolean = false
    override fun hideSysBar() {}
    override fun keepStatusBarHidden(): Boolean = true

    override fun init() {
        AppLog.i("TV", "TvMainActivity init")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvApp(modifier = Modifier.fillMaxSize())
            }
        }
    }
}
