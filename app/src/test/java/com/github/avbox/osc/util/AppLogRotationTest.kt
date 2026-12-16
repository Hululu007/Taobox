package com.github.avbox.osc.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日志轮转阈值测试：AppLog 落盘已统一走 DiagLog（单一 diag.log），
 * 轮转语义在 DiagLog.file()——超 4MB 时旧日志转 .1 备份。
 * 阈值常量从 DiagLog 提取为公开常量以便测试锚定真实实现。
 */
class AppLogRotationTest {

    @Test
    fun keepsWritingBelowThreshold() {
        assertFalse(DiagLog.shouldRotate(0L))
        assertFalse(DiagLog.shouldRotate(3L * 1024 * 1024))
        assertFalse(DiagLog.shouldRotate(DiagLog.ROTATE_THRESHOLD_BYTES - 1))
    }

    @Test
    fun rotatesAboveThreshold() {
        // 与 DiagLog.file() 实际行为一致：严格大于阈值才轮转（等于不轮）
        assertTrue(DiagLog.shouldRotate(DiagLog.ROTATE_THRESHOLD_BYTES + 1))
        assertTrue(DiagLog.shouldRotate(DiagLog.ROTATE_THRESHOLD_BYTES + 1024))
        assertFalse(DiagLog.shouldRotate(DiagLog.ROTATE_THRESHOLD_BYTES))
    }
}
