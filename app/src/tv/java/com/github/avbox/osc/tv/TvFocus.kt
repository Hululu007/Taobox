package com.github.avbox.osc.tv

import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable

/** TV 遥控器焦点卡片：获得焦点时放大+高亮边框，供各列表项复用。 */
@Composable
fun tvFocusable(
    requester: FocusRequester? = null,
    onFocus: (Boolean) -> Unit = {},
): Modifier {
    var focused by remember { mutableStateOf(false) }
    var m = Modifier
        .onFocusChanged { state ->
            focused = state.isFocused
            onFocus(state.isFocused)
        }
    if (requester != null) m = m.focusRequester(requester)
    return m
}

/** 焦点状态色：TV 上获得焦点的卡片用主色描边。 */
object TvFocus {
    const val SCALE_FOCUSED = 1.06f
    const val SCALE_NORMAL = 1f
}
