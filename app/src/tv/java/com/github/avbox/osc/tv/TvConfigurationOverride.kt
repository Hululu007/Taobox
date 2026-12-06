package com.github.avbox.osc.tv

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration

/**
 * TV 版显示适配。
 *
 * TV 版复用手机版的首页/详情页 UI（共享代码），那些页面按窗口尺寸决定布局：
 * 1) hero 大背景图高度 = f(screenHeightDp) —— 手机横屏时屏幕很高，背景图会撑得过大，
 *    这里把 screenHeightDp 收敛到宽高比合理的值（电视 16:9），背景图按电视比例显示；
 * 2) flatHero（宽屏扁平布局）判定 = smallestScreenWidthDp >= 600 —— 手机横屏时短边不足 600，
 *    这里提升到宽屏档，让横屏页面走扁平布局而不是竖屏大海报。
 *
 * 其余尺寸（卡片宽高、间距、字号等）全部保持共享页面原样，不做拉伸。
 */
@Composable
fun TvConfigurationOverride(content: @Composable () -> Unit) {
    val actual = LocalConfiguration.current
    val tv = remember(actual) {
        val widthDp = actual.screenWidthDp
        val heightDp = actual.screenHeightDp
        // 电视 16:9 比例：高度按宽度推算，避免竖长屏把 hero 背景撑得过高
        val tvHeightDp = if (widthDp > 0) (widthDp * 9f / 16f).toInt().coerceAtLeast(heightDp.coerceAtMost(widthDp)) else heightDp
        Configuration(actual).apply {
            screenWidthDp = widthDp
            screenHeightDp = tvHeightDp
            // 提升到宽屏档：让 flatHero / 宽屏分支生效（>=600）
            smallestScreenWidthDp = maxOf(actual.smallestScreenWidthDp, 600)
            screenLayout = Configuration.SCREENLAYOUT_SIZE_LARGE
        }
    }
    CompositionLocalProvider(LocalConfiguration provides tv) {
        content()
    }
}
