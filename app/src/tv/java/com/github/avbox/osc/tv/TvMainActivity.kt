package com.github.avbox.osc.tv

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/**
 * 电视版独立入口。直接继承 AppCompatActivity（不依赖 BaseActivity，避免 flavor 源集可见性问题）。
 * 浏览页在此 Compose 承载，播放走 startActivity(DetailActivity) 复用现有播放内核。
 * 手机版 MainActivity 完全不动。
 */
class TvMainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("TV TvMainActivity onCreate")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvConfigurationOverride {
                    TvApp(modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}
