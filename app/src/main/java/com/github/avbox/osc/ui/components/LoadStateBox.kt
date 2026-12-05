@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.github.avbox.osc.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

sealed interface LoadState {
    data object Loading : LoadState
    data object Empty : LoadState
    data class Error(val message: String? = null) : LoadState
}

@Composable
fun LoadStateBox(
    state: LoadState,
    emptyText: String,
    errorText: String,
    retryText: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    emptyIconRes: Int? = null,
    loadingContent: @Composable () -> Unit = { ContainedLoadingIndicator(Modifier.size(64.dp)) },
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        when (state) {
            LoadState.Loading -> loadingContent()

            LoadState.Empty -> if (emptyIconRes == null) {
                StateText(emptyText)
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        painter = painterResource(emptyIconRes),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(64.dp),
                    )
                    StateText(emptyText)
                }
            }

            is LoadState.Error -> Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StateText(state.message ?: errorText)
                if (onRetry != null) {
                    FilledTonalButton(onClick = onRetry) {
                        Text(text = retryText)
                    }
                }
            }
        }
    }
}

@Composable
private fun StateText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/**
 * 加载态切换动画包装（上游 LoadStateOverlay 思路，适配我们的 Int 图标资源）：
 * data 非 null 时显示对应加载/空/错误态，状态间淡入淡出过渡；null 时不占位。
 * 用法：LoadStateOverlay(data = if (loading) LoadStateOverlayData(LoadState.Loading) else null)
 */
@androidx.compose.runtime.Immutable
data class LoadStateOverlayData(
    val state: LoadState,
    val emptyText: String = "",
    val emptyIconRes: Int? = null,
    val errorText: String = "",
    val retryText: String = "",
    val onRetry: (() -> Unit)? = null,
) {
    val contentKey: Any
        get() = when (val s = state) {
            LoadState.Loading -> "loading"
            LoadState.Empty -> "empty:$emptyText"
            is LoadState.Error -> "error:${s.message}"
        }
}

@Composable
fun LoadStateOverlay(
    data: LoadStateOverlayData?,
    modifier: Modifier = Modifier,
) {
    androidx.compose.animation.AnimatedContent(
        targetState = data,
        modifier = modifier,
        transitionSpec = {
            fadeIn() togetherWith fadeOut()
        },
        contentKey = { it?.contentKey },
        label = "loadStateOverlay",
    ) { current ->
        if (current != null) {
            LoadStateBox(
                state = current.state,
                emptyText = current.emptyText,
                errorText = current.errorText,
                retryText = current.retryText,
                onRetry = current.onRetry,
                emptyIconRes = current.emptyIconRes,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}
