package com.github.avbox.osc.tv

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import com.github.avbox.osc.ui.components.SheetHostScaffold
import com.github.avbox.osc.ui.page.PreferenceSettingsScreen
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/** TV 版偏好设置（横屏）。复用手机版页面内容，不继承 BaseActivity（避免锁竖屏）。 */
class TvPreferenceSettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("TV TvPreferenceSettingsActivity")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvConfigurationOverride {
                    SheetHostScaffold {
                        PreferenceSettingsScreen(onNavigateBack = { finish() })
                    }
                }
            }
        }
    }
}