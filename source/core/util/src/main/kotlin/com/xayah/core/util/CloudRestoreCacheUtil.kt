package com.xayah.core.util

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * 云端恢复缓存：恢复时把归档落到 App 私有缓存目录，校验通过后保留复用，
 * 支持整档缓存命中与分卷断点续传，并用总大小上限（LRU）防止无限膨胀。
 *
 * 存放位置固定在 `context.filesDir()/cloud_restore_cache`，**不能**放在
 * `PathUtil.getCloudTmpDir()` 下：云端 Service 的 `clear()` 会整目录删除暂存区。
 */
object CloudRestoreCacheUtil {
    /** 缓存上限 8 GiB；超出时按 entry 最后修改时间从旧到新清理（当前写入的 entry 永不清理） */
    const val MAX_CACHE_BYTES = 8L * 1024 * 1024 * 1024

    data class Entry(
        val key: String,
        val size: Long,
        val lastModified: Long,
    )

    /** SHA-256 缓存键：`<namespace>|<src>` → 64 位小写十六进制 */
    fun cacheKey(namespace: String, src: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest("$namespace|$src".toByteArray(Charsets.UTF_8)))

    /** 只有完整对象能放入上限内才允许进入持久化恢复缓存；未知/负数大小一律不缓存。 */
    fun canCache(size: Long, maxBytes: Long = MAX_CACHE_BYTES): Boolean =
        size >= 0L && maxBytes > 0L && size <= maxBytes

    fun md5Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("MD5").digest(bytes))

    /** 流式计算文件 MD5（不整文件读入内存）；读失败返回 null */
    fun md5Hex(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("MD5")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 16)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        hex(digest.digest())
    }.getOrNull()

    /**
     * 校验 [file] 的 MD5 是否等于 [expected]（`.md5` 文件内容）。
     * 兼容 `md5sum` 的 `<hash>  <filename>` 写法；空值/格式不对/读失败一律 false。
     */
    fun verifyMd5(file: File, expected: String): Boolean {
        val want = expected.trim().lowercase().substringBefore(' ').substringBefore('\t')
        if (want.length != 32) return false
        val actual = md5Hex(file) ?: return false
        return actual == want
    }

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            out.append(HEX[(b.toInt() shr 4) and 0xF])
            out.append(HEX[b.toInt() and 0xF])
        }
        return out.toString()
    }

    private val HEX = "0123456789abcdef".toCharArray()

    /**
     * 选出需要清理的 entry key 列表：按 lastModified 升序累加，超过 [maxBytes] 的旧项被选中。
     * [protectedKey]（当前正在写入的 entry）永不清理；清理后仍超限也不再动它。
     */
    fun selectEvictions(
        entries: List<Entry>,
        maxBytes: Long,
        protectedKey: String? = null,
        reserveBytes: Long = 0L,
    ): List<String> {
        if (maxBytes <= 0L) return emptyList()
        val sorted = entries.sortedBy { it.lastModified }
        var total = sorted.sumOf { it.size.coerceAtLeast(0L) } + reserveBytes.coerceAtLeast(0L)
        if (total <= maxBytes) return emptyList()
        val evict = mutableListOf<String>()
        for (entry in sorted) {
            if (total <= maxBytes) break
            if (entry.key == protectedKey) continue
            evict += entry.key
            total -= entry.size.coerceAtLeast(0L)
        }
        return evict
    }
}
