package com.github.avbox.osc.tv

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

/**
 * TV 版配置覆盖。
 *
 * TV 版复用手机版的首页/详情页 UI（共享代码），而那些页面按屏幕尺寸决定布局：
 * 小屏竖屏手机会渲染大海报 hero/背景，在电视或手机横屏下显得过大。
 *
 * 这里不改任何共享代码，而是在 TV 侧用 CompositionLocalProvider 覆盖 LocalConfiguration，
 * 让共享页面读到"按宽度算"的 TV 尺寸，从而走宽屏/横屏那一套布局，海报和背景图尺寸正常。
 */
@Composable
fun TvConfigurationOverride(content: @Composable () -> Unit) {
    val actual = LocalConfiguration.current
    val tv = remember(actual) {
        val widthDp = actual.screenWidthDp
        val heightDp = actual.screenHeightDp
        Configuration(actual).apply {
            screenWidthDp = widthDp
            screenHeightDp = maxOf(heightDp, widthDp)
            smallestScreenWidthDp = maxOf(actual.smallestScreenWidthDp, widthDp)
            screenLayout = Configuration.SCREENLAYOUT_SIZE_LARGE
        }
    }
    CompositionLocalProvider(LocalConfiguration provides tv) {
        content()
    }
}
