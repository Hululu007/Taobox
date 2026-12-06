package com.github.avbox.osc.tv

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.github.avbox.osc.api.AppBootstrap
import com.github.avbox.osc.ui.page.RecordsPage
import com.github.avbox.osc.ui.theme.AVBoxTheme
import com.github.avbox.osc.util.AppLog

/**
 * TV 版记录页（历史 / 收藏 / 追剧），横屏。
 * 复用手机版 RecordsPage，独立 Activity 保证从一开始就横屏。
 */
class TvRecordsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.i("TV TvRecordsActivity")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContent {
            AVBoxTheme {
                TvConfigurationOverride {
                    Box(modifier = Modifier.fillMaxSize()) {
                        RecordsPage(contentPadding = PaddingValues(0.dp))
                    }
                }
            }
        }
    }
}
