package com.xayah.core.data.repository

import com.xayah.core.network.client.CloudClient
import com.xayah.libpickyou.parcelables.DirChildrenParcelable
import com.xayah.libpickyou.parcelables.FileParcelable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

class CloudUploadTransactionTest {
    private val directory = "/backups/app"
    private val archive = "user.tar"

    private class Remote {
        val files = linkedMapOf<String, String>()
        var beforeRename: (String, String) -> Unit = { _, _ -> }
        var afterRename: (String, String) -> Unit = { _, _ -> }
        var failCleanup = false
        val client = Proxy.newProxyInstance(
            CloudClient::class.java.classLoader, arrayOf(CloudClient::class.java)
        ) { _, method, args ->
            val path = args?.firstOrNull() as? String ?: ""
            when (method.name) {
                "mkdirRecursively" -> Unit
                "exists" -> files.containsKey(path)
                "listFiles" -> DirChildrenParcelable(
                    files = files.keys.filter { it.substringBeforeLast('/') == path }
                        .mapTo(mutableListOf()) { FileParcelable(it.substringAfterLast('/'), 0L) },
                    directories = mutableListOf(),
                )
                "renameTo" -> {
                    val target = args!![1] as String
                    beforeRename(path, target)
                    check(!files.containsKey(target)) { "Target exists: $target" }
                    files[target] = files.remove(path) ?: throw IOException("Missing: $path")
                    afterRename(path, target)
                    Unit
                }
                "deleteFile" -> { files.remove(path); Unit }
                "deleteRecursively" -> {
                    if (failCleanup) throw IOException("Cleanup failed")
                    files.keys.removeAll { it.startsWith("$path/") }
                    Unit
                }
                else -> error("Unexpected call: ${method.name}")
            }
        } as CloudClient
    }

    private suspend fun replace(remote: Remote, contents: Map<String, String>) {
        CloudUploadTransaction.replace(remote.client, directory, archive, contents.keys.toList(), { staging ->
            contents.forEach { (name, content) -> remote.files["$staging/$name"] = content }
        }, {})
    }

    @Test
    fun `same sized new volumes replace old bytes and remove old tail`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive.part.aaa"] = "OLD1"
        remote.files["$directory/$archive.part.aab"] = "OLD2"
        remote.files["$directory/$archive.part.aac"] = "tail"
        remote.files["$directory/other.tar"] = "unrelated"
        replace(remote, mapOf("$archive.part.aaa" to "NEW1", "$archive.part.aab" to "NEW2"))
        assertEquals(mapOf("$directory/$archive.part.aaa" to "NEW1", "$directory/$archive.part.aab" to "NEW2", "$directory/other.tar" to "unrelated"), remote.files)
    }

    @Test
    fun `whole and split formats replace each other including checksum`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        remote.files["$directory/$archive.md5"] = "old checksum"
        replace(remote, mapOf("$archive.part.aaa" to "new", "$archive.md5" to "new checksum"))
        assertFalse(remote.files.containsKey("$directory/$archive"))
        assertEquals("new checksum", remote.files["$directory/$archive.md5"])
        replace(remote, mapOf(archive to "whole"))
        assertEquals(mapOf("$directory/$archive" to "whole"), remote.files)
    }

    @Test
    fun `failed upload leaves old archive untouched`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        val failure = runCatching {
            CloudUploadTransaction.replace(remote.client, directory, archive, listOf(archive), { staging ->
                remote.files["$staging/$archive"] = "partial"
                throw IOException("Upload interrupted")
            }, {})
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(mapOf("$directory/$archive" to "old"), remote.files)
    }

    @Test
    fun `failed publication rolls back all previously moved files`() = runBlocking {
        val remote = Remote()
        val old = mapOf("$directory/$archive.part.aaa" to "old1", "$directory/$archive.part.aab" to "old2")
        remote.files.putAll(old)
        remote.beforeRename = { src, dst ->
            if (!src.contains("/previous/") && dst == "$directory/$archive.part.aab") throw IOException("MOVE failed")
        }
        assertTrue(runCatching { replace(remote, mapOf("$archive.part.aaa" to "new1", "$archive.part.aab" to "new2")) }.isFailure)
        assertEquals(old, remote.files)
    }

    @Test
    fun `lost move response still restores old file`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        remote.afterRename = { _, dst ->
            if (dst.contains("/previous/")) throw IOException("Lost response")
        }
        assertTrue(runCatching { replace(remote, mapOf(archive to "new")) }.isFailure)
        assertEquals(mapOf("$directory/$archive" to "old"), remote.files)
    }

    @Test
    fun `rollback failure preserves recovery files`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        remote.beforeRename = { _, dst ->
            if (dst == "$directory/$archive") throw IOException("Connection lost")
        }
        val failure = runCatching { replace(remote, mapOf(archive to "new")) }.exceptionOrNull()
        assertTrue(failure!!.message!!.contains("recovery files retained"))
        assertTrue(remote.files.any { (path, content) -> path.contains("/previous/") && content == "old" })
    }

    @Test
    fun `cancellation propagates and preserves old archive`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        val failure = runCatching {
            CloudUploadTransaction.replace(remote.client, directory, archive, listOf(archive), {
                throw CancellationException("Cancelled")
            }, {})
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(mapOf("$directory/$archive" to "old"), remote.files)
    }

    @Test
    fun `cleanup failure keeps successful publication`() = runBlocking {
        val remote = Remote()
        remote.files["$directory/$archive"] = "old"
        remote.failCleanup = true
        replace(remote, mapOf(archive to "new"))
        assertEquals("new", remote.files["$directory/$archive"])
    }
}
