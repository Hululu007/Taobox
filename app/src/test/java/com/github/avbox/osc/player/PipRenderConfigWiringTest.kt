package com.github.avbox.osc.player

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PipRenderConfigWiringTest {
    @Test
    fun pipForcesTextureInSessionConfigAndBackgroundRecovery() {
        val config = source("app/src/main/java/com/github/avbox/osc/player/PlaybackConfigDelegate.kt")
        val container = source("app/src/main/java/com/github/avbox/osc/ui/player/PlayContainer.kt")
        val applier = source("app/src/main/java/com/github/avbox/osc/player/KernelConfigApplier.kt")
        assertTrue(config.contains("if (KV.get(KVKeys.PIP_ON_LEAVE, false)) 0 else KV.get(KVKeys.PLAY_RENDER, 1)"))
        assertTrue(container.contains("com.github.avbox.osc.util.KVKeys.PIP_ON_LEAVE"))
        assertTrue(container.contains("if (renderType != 1) return"))
        assertTrue(applier.contains("if (KV.get(KVKeys.PIP_ON_LEAVE, false)) renderType = 0"))
    }

    private fun source(path: String): String {
        val direct = File(path)
        return if (direct.exists()) direct.readText() else File("..", path).readText()
    }
}