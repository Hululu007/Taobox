package com.github.avbox.osc.ui

import androidx.activity.ComponentActivity

/**
 * Compose UI 测试宿主 Activity（createAndroidComposeRule 用）。
 * 主源码零引用是有意的：它只作为测试基础设施存在（app/src/test 六个 Compose 测试的宿主）。
 */
class ComposeTestActivity : ComponentActivity()
