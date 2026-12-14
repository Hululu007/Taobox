package com.github.avbox.osc.download

/**
 * 任务级解析上下文：HLS 分片 404 海啸（token 短命源，如 svip 的 /redirect/<token>）
 * 触发重新解析清单刷新 token 续下时，需要 vod/flag/index 重新走 DirectLinkResolver。
 */
data class HlsRefreshContext(
    val vodName: String,
    val episodeName: String,
    /** 源 key（如 "剧迷"），resolve 用它找 spider。 */
    val sourceKey: String,
    /** 源的 vodId。 */
    val vodId: String,
    /** 线路 flag（如 "专线"/"1080P"）。 */
    val playFlag: String,
    /** 集索引（seriesMap[flag] 内下标）。 */
    val playIndex: Int,
    /** 原始 series.url（getPlay 的入参）。 */
    val seriesRawUrl: String,
)
