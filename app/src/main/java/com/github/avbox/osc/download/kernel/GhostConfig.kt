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
    private const val KEY_FINGERPRINT = "ghost_fingerprint_enabled"
    private const val KEY_WORKERS = "ghost_kernel_workers"
    private const val KEY_IDENTITY = "ghost_identity_presets"

    /** 是否启用 Ghost 内核（默认关闭，保留原 FmDownload 行为）。 */
    var enabled: Boolean
        get() = KV.get(KEY_ENABLED, false)
        set(v) { KV.put(KEY_ENABLED, v) }

    /**
     * 是否启用 TLS 指纹通道（curl-impersonate）。
     * 默认关闭：自编译的 BoringSSL 与部分 CDN 握手不兼容，
     * 会把本来能下的源搞坏（SSLHandshakeException: connection closed）。
     */
    var fingerprintEnabled: Boolean
        get() = KV.get(KEY_FINGERPRINT, false)
        set(v) { KV.put(KEY_FINGERPRINT, v) }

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

    /**
     * 写入默认预设：只补缺失的，不覆盖用户已有的。
     * 用户可能自己配了更合适的规则，不能被内置预设冲掉。
     */
    fun initDefaultIdentity() {
        val existing = GhostIdentity.presets()
        if (existing.isEmpty()) {
            GhostIdentity.save(GhostIdentity.defaultPresets())
            return
        }
        // 已有的 hosts 集合里已覆盖的域名组不再重复添加
        val covered = existing.flatMap { it.hosts }.map { it.lowercase() }.toSet()
        val missing = GhostIdentity.defaultPresets().filter { p ->
            p.hosts.none { it.lowercase() in covered }
        }
        if (missing.isNotEmpty()) {
            GhostIdentity.save(existing + missing)
        }
    }
}
