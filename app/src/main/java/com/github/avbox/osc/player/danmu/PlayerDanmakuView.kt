package com.github.avbox.osc.player.danmu

import android.content.Context
import android.util.AttributeSet
import master.flame.danmaku.danmaku.model.android.DanmakuContext
import master.flame.danmaku.danmaku.parser.BaseDanmakuParser
import master.flame.danmaku.ui.widget.DanmakuView

/**
 * XML-inflated danmaku surface used by view_play_container.xml.
 *
 * This class is referenced by layout XML, not by a direct Kotlin constructor call. It must remain
 * in the release APK even when R8 cannot see a Java call site.
 */
class PlayerDanmakuView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : DanmakuView(context, attrs, defStyleAttr) {

    override fun prepare(parser: BaseDanmakuParser?, context: DanmakuContext?) {
        super.prepare(parser, context)
        handler?.setIdleSleep(false)
        handler?.enableNonBlockMode(true)
    }
}