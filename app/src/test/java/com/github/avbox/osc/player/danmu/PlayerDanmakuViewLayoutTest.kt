package com.github.avbox.osc.player.danmu

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PlayerDanmakuViewLayoutTest {
    @Test
    fun xmlInflatedDanmakuClassExistsWithInflaterConstructor() {
        val layout = source("app/src/main/res/layout/view_play_container.xml")
        val className = "com.github.avbox.osc.player.danmu.PlayerDanmakuView"
        assertTrue(layout.contains(className))
        val source = source("app/src/main/java/com/github/avbox/osc/player/danmu/PlayerDanmakuView.kt")
        assertTrue(source.contains("class PlayerDanmakuView @JvmOverloads constructor"))
        assertTrue(source.contains("attrs: AttributeSet? = null"))
        assertTrue(source.contains("defStyleAttr: Int = 0"))
        assertTrue(source.contains(": DanmakuView(context, attrs, defStyleAttr)"))
    }

    private fun source(path: String): String {
        val direct = File(path)
        return if (direct.exists()) direct.readText() else File("..", path).readText()
    }
}