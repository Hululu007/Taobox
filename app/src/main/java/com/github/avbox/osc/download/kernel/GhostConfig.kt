package com.github.avbox.osc.download.kernel

import com.github.avbox.osc.util.KV

/**
 * Ghost 内核开关与参数。
 *
 * 设置页可切换「Ghost 下载内核」：
 *  - 内核模式：直链下载走 Ghost 内核（动态拆分慢分片 + 自动加速 + 严格 Range 校验）
 *  - 频率/线程数等参数
 */
object GhostConfig {

    private const val KEY_ENABLED = "ghost_kernel_enabled"
    private const val KEY_WORKERS = "ghost_kernel_workers"
    private const val KEY_IDENTITY = "ghost_identity_presets"

    /** 是否启用 Ghost 内核（默认关闭，保留原 FmDownload 行为）。 */
    var enabled: Boolean
        get() = KV.get(KEY_ENABLED, false)
        set(v) { KV.put(KEY_ENABLED, v) }

    /** 初始并发分片数。 */
    var workers: Int
        get() = KV.get(KEY_WORKERS, 8).coerceIn(1, 32)
        set(v) { KV.put(KEY_WORKERS, v.coerceIn(1, 32)) }

    /** 身份预设是否已配置。 */
    fun hasIdentity(): Boolean = GhostIdentity.presets().isNotEmpty()

    /** 保存身份预设。 */
    fun saveIdentity(list: List<GhostIdentity.Preset>) = GhostIdentity.save(list)

    /** 读取身份预设。 */
    fun identity(): List<GhostIdentity.Preset> = GhostIdentity.presets()

    /** 写入默认预设（首次开启时）。 */
    fun initDefaultIdentity() {
        if (!hasIdentity()) {
            GhostIdentity.save(GhostIdentity.defaultPresets())
        }
    }
}
