package com.github.avbox.osc.tv

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.github.avbox.osc.ui.SearchScreen
import com.github.avbox.osc.ui.components.SheetHostScaffold
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/**
 * TV 版搜索页（横屏）。复用手机版 SearchScreen，独立 Activity 保证从一开始就横屏，
 * 避免进入后先竖屏再旋转两次。
 */
class TvSearchActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("TV TvSearchActivity")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvConfigurationOverride {
                    SheetHostScaffold {
                        SearchScreen()
                    }
                }
            }
        }
    }
}
