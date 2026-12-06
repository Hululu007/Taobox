package com.github.avbox.osc.tv

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.github.avbox.osc.ui.page.ConfigManageScreen
import com.github.avbox.osc.ui.components.SheetHostScaffold
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/**
 * TV 版订阅源管理（横屏）。
 * 直接复用手机版的 ConfigManageScreen 页面内容，但不复用其 Activity：
 * 手机版 Activity 继承 BaseActivity 会锁竖屏，TV 需要横屏 + 遥控操作。
 */
class TvConfigManageActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("TV TvConfigManageActivity")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvConfigurationOverride {
                    SheetHostScaffold {
                        ConfigManageScreen(onNavigateBack = { finish() })
                    }
                }
            }
        }
    }
}
