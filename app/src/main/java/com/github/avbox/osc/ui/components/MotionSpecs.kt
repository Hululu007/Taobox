package com.github.avbox.osc.ui.components

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable

/**
 * 统一动画规格（上游 MotionSpecs 移植）：全部走 Material 3 Expressive motionScheme，
 * 空间位移用 spatial spring（有回弹质感），透明度/颜色用 effects tween。
 * 替代各处手写的 tween/spring，让全 App 动画节奏一致、丝滑。
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> motionFastSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.fastSpatialSpec()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> motionSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultSpatialSpec()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> motionSlowSpatialSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.slowSpatialSpec()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun <T> motionEffectsSpec(): FiniteAnimationSpec<T> = MaterialTheme.motionScheme.defaultEffectsSpec()