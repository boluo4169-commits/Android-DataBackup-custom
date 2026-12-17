package com.xayah.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 恢复缓存纯逻辑单测：key 稳定、MD5 校验（含 md5sum 文本格式）、LRU 清理选择。
 * 正确性底线：校验失败绝不能被当作缓存命中；当前写入项绝不能被清理。
 */
class CloudRestoreCacheUtilTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `cache key is deterministic and namespace sensitive`() {
        val a = CloudRestoreCacheUtil.cacheKey("webdav|/apps", "/apps/com.foo/user.tar.zst")
        val b = CloudRestoreCacheUtil.cacheKey("webdav|/apps", "/apps/com.foo/user.tar.zst")
        val c = CloudRestoreCacheUtil.cacheKey("other|/apps", "/apps/com.foo/user.tar.zst")
        assertEquals(64, a.length)
        assertEquals(a, b)
        assertNotEquals(a, c)
        assertTrue(a.all { it in "0123456789abcdef" })
    }

    @Test
    fun `md5 hex matches known vectors`() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", CloudRestoreCacheUtil.md5Hex(ByteArray(0)))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", CloudRestoreCacheUtil.md5Hex("abc".toByteArray()))
    }

    @Test
    fun `verify md5 accepts plain and md5sum formats`() {
        val file = File(folder.root, "a.bin")
        file.writeText("abc")
        val md5 = "900150983cd24fb0d6963f7d28e17f72"

        assertTrue(CloudRestoreCacheUtil.verifyMd5(file, md5))
        assertTrue(CloudRestoreCacheUtil.verifyMd5(file, "  ${md5.uppercase()}\n"))
        assertTrue(CloudRestoreCacheUtil.verifyMd5(file, "$md5  a.bin"))
        assertTrue(CloudRestoreCacheUtil.verifyMd5(file, "$md5\ta.bin"))
    }

    @Test
    fun `verify md5 rejects mismatch, empty, garbage and missing file`() {
        val file = File(folder.root, "a.bin")
        file.writeText("abc")

        assertFalse(CloudRestoreCacheUtil.verifyMd5(file, ""))
        assertFalse(CloudRestoreCacheUtil.verifyMd5(file, "not-a-md5"))
        assertFalse(CloudRestoreCacheUtil.verifyMd5(file, "00000000000000000000000000000000"))
        assertFalse(CloudRestoreCacheUtil.verifyMd5(File(folder.root, "missing.bin"), "900150983cd24fb0d6963f7d28e17f72"))
    }

    @Test
    fun `md5 of file equals md5 of bytes`() {
        val file = File(folder.root, "big.bin")
        val bytes = ByteArray(200_000) { (it % 251).toByte() }
        file.writeBytes(bytes)
        assertEquals(CloudRestoreCacheUtil.md5Hex(bytes), CloudRestoreCacheUtil.md5Hex(file))
    }

    @Test
    fun `eviction selects oldest entries until under limit`() {
        val entries = listOf(
            CloudRestoreCacheUtil.Entry("old", 400, 1),
            CloudRestoreCacheUtil.Entry("mid", 400, 2),
            CloudRestoreCacheUtil.Entry("new", 400, 3),
        )
        // 总 1200，上限 500 → 需清掉 old + mid，剩 new(400)
        assertEquals(listOf("old", "mid"), CloudRestoreCacheUtil.selectEvictions(entries, 500))
    }

    @Test
    fun `eviction never removes protected entry`() {
        val entries = listOf(
            CloudRestoreCacheUtil.Entry("old", 400, 1),
            CloudRestoreCacheUtil.Entry("current", 400, 2),
            CloudRestoreCacheUtil.Entry("new", 400, 3),
        )
        // 总 1200，上限 500：current 受保护 → 清 old + new，剩 current
        val evicted = CloudRestoreCacheUtil.selectEvictions(entries, 500, protectedKey = "current")
        assertEquals(listOf("old", "new"), evicted)
        assertFalse(evicted.contains("current"))
    }

    @Test
    fun `eviction noop under limit or invalid limit`() {
        val entries = listOf(CloudRestoreCacheUtil.Entry("a", 100, 1))
        assertEquals(emptyList<String>(), CloudRestoreCacheUtil.selectEvictions(entries, 1000))
        assertEquals(emptyList<String>(), CloudRestoreCacheUtil.selectEvictions(entries, 0))
    }

    @Test
    fun `cache admission rejects unknown and oversized objects`() {
        assertTrue(CloudRestoreCacheUtil.canCache(0, 100))
        assertTrue(CloudRestoreCacheUtil.canCache(100, 100))
        assertFalse(CloudRestoreCacheUtil.canCache(101, 100))
        assertFalse(CloudRestoreCacheUtil.canCache(-1, 100))
        assertFalse(CloudRestoreCacheUtil.canCache(10, 0))
    }

    @Test
    fun `eviction reserves room for incoming object before writing`() {
        val entries = listOf(
            CloudRestoreCacheUtil.Entry("old", 300, 1),
            CloudRestoreCacheUtil.Entry("new", 300, 2),
        )
        assertEquals(
            listOf("old"),
            CloudRestoreCacheUtil.selectEvictions(entries, 800, reserveBytes = 500),
        )
    }
}
