package com.github.avbox.osc.download.kernel

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Ghost-Downloader-3 内核移植：断点记录文件。
 *
 * 移植自 Ghost features/http_pack/task.py 的 _loadRecord() / _supervise()：
 * 用 .ghd 文件记录每个分片的 (start, position, end) 三个 64 位整数，
 * 每 24 字节一个分片，little-endian。断点续传时读回来恢复进度。
 */
class GhostRecord(private val file: File) {

    companion object {
        private const val BYTES_PER_WORKER = 24

        /** 读取断点记录，返回各分片的 (start, position, end)。 */
        fun load(file: File): List<Triple<Long, Long, Long>> {
            if (!file.exists()) return emptyList()
            return runCatching {
                val data = file.readBytes()
                val out = ArrayList<Triple<Long, Long, Long>>()
                val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                while (buf.remaining() >= BYTES_PER_WORKER) {
                    val start = buf.long
                    val position = buf.long
                    val end = buf.long
                    out.add(Triple(start, position, end))
                }
                out
            }.getOrDefault(emptyList())
        }

        /** 写入断点记录。 */
        fun save(file: File, workers: List<Triple<Long, Long, Long>>) {
            runCatching {
                file.parentFile?.mkdirs()
                val buf = ByteBuffer.allocate(workers.size * BYTES_PER_WORKER).order(ByteOrder.LITTLE_ENDIAN)
                workers.forEach { (start, position, end) ->
                    buf.putLong(start)
                    buf.putLong(position)
                    buf.putLong(end)
                }
                file.writeBytes(buf.array())
            }
        }
    }

    /** 记录当前所有分片进度。 */
    fun save(workers: List<GhostScheduler.Worker>) {
        Companion.save(
            file,
            workers.map { Triple(it.start, it.position, it.end) },
        )
    }

    /** 读取记录的进度。 */
    fun load(): List<Triple<Long, Long, Long>> = Companion.load(file)

    /** 删除记录文件。 */
    fun delete() {
        runCatching { file.delete() }
    }
}
