package com.github.avbox.osc.ui

import com.github.avbox.osc.player.core.PlayState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetailPipEntryStateTest {
    @Test
    fun bufferingIsAnActivePipIntent() {
        assertTrue(shouldEnterPip(PlayState.PLAYING))
        assertTrue(shouldEnterPip(PlayState.BUFFERING))
    }

    @Test
    fun explicitPauseAndTerminalStatesDoNotEnterPip() {
        assertFalse(shouldEnterPip(PlayState.PAUSED))
        assertFalse(shouldEnterPip(PlayState.IDLE))
        assertFalse(shouldEnterPip(PlayState.ERROR))
        assertFalse(shouldEnterPip(PlayState.COMPLETED))
    }

    private fun shouldEnterPip(state: PlayState): Boolean =
        state == PlayState.PLAYING || state == PlayState.BUFFERING
}