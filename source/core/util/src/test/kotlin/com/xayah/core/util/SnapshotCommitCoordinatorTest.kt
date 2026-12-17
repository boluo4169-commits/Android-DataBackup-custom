package com.xayah.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest

class SnapshotCommitCoordinatorTest {
    private class FakeStore : SnapshotRemoteStore {
        val files = mutableMapOf<String, ByteArray>()
        val dirs = mutableSetOf<String>()
        val ops = mutableListOf<String>()
        var failOn: ((String) -> Boolean)? = null

        private fun norm(path: String) = path.trimEnd('/')
        private fun parent(path: String): String {
            val p = norm(path)
            val idx = p.lastIndexOf('/')
            return if (idx <= 0) "" else p.substring(0, idx)
        }
        private fun check(op: String) {
            ops += op
            if (failOn?.invoke(op) == true) throw IOException("injected failure: $op")
        }
        override fun existsStrict(path: String): Boolean = norm(path) in files || norm(path) in dirs
        override fun listEntriesStrict(dir: String): List<SnapshotRemoteStore.RemoteEntry>? {
            val d = norm(dir)
            if (d !in dirs) return null
            val out = mutableListOf<SnapshotRemoteStore.RemoteEntry>()
            files.keys.filter { parent(it) == d }.forEach { out += SnapshotRemoteStore.RemoteEntry(it.substringAfterLast('/'), files.getValue(it).size.toLong(), false) }
            dirs.filter { it != d && parent(it) == d }.forEach { out += SnapshotRemoteStore.RemoteEntry(it.substringAfterLast('/'), -1L, true) }
            return out
        }
        override fun readTextStrict(path: String): String? = files[norm(path)]?.toString(Charsets.UTF_8)
        override fun openInputStreamStrict(path: String): InputStream? =
            files[norm(path)]?.let { ByteArrayInputStream(it) }
        override fun writeNewTextStrict(path: String, text: String) {
            val p = norm(path)
            if (existsStrict(p)) throw IOException("already exists: $p")
            mkdirsStrict(parent(p))
            check("write:$p")
            files[p] = text.toByteArray(Charsets.UTF_8)
        }
        override fun uploadNewFileStrict(localFile: File, remoteDir: String, onUploading: (Long, Long) -> Unit) {
            val remotePath = "${norm(remoteDir)}/${localFile.name}"
            if (existsStrict(remotePath)) throw IOException("already exists: $remotePath")
            mkdirsStrict(remoteDir)
            check("upload:$remotePath")
            files[remotePath] = localFile.readBytes()
            onUploading(localFile.length(), localFile.length())
        }
        override fun replaceTextStrict(path: String, text: String) {
            val p = norm(path)
            check("replace:$p")
            mkdirsStrict(parent(p))
            files[p] = text.toByteArray(Charsets.UTF_8)
        }
        override fun deleteFileStrict(path: String) {
            check("delete:$path")
            files.remove(norm(path))
        }
        override fun deleteDirRecursivelyStrict(dir: String) {
            val d = norm(dir)
            check("deleteDir:$d")
            files.keys.removeIf { it == d || it.startsWith("$d/") }
            dirs.removeIf { it == d || it.startsWith("$d/") }
        }
        override fun mkdirsStrict(dir: String) {
            var cur = norm(dir)
            if (cur.isEmpty()) return
            while (cur.isNotEmpty()) {
                dirs += cur
                cur = parent(cur)
            }
            ops += "mkdir:${norm(dir)}"
        }
    }

    private fun md5Of(vararg files: File): String {
        val digest = MessageDigest.getInstance("MD5")
        files.forEach { digest.update(it.readBytes()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun tempFile(name: String, content: String): File {
        val dir = Files.createTempDirectory("snapshot-commit-test").toFile().apply { deleteOnExit() }
        return File(dir, name).apply { writeText(content); deleteOnExit() }
    }

    private fun obj(id: String, archiveName: String, vararg parts: Pair<String, File>): FileSnapshotChainUtil.SnapshotObject {
        val md5 = md5Of(*parts.map { it.second }.toTypedArray())
        val total = parts.sumOf { it.second.length() }
        return FileSnapshotChainUtil.SnapshotObject(
            objectId = id,
            archiveName = archiveName,
            md5 = md5,
            totalSize = total,
            parts = parts.map { FileSnapshotChainUtil.ObjectPart(it.first, it.second.length()) },
        )
    }

    private fun manifest(
        id: String,
        base: FileSnapshotChainUtil.SnapshotObject,
        steps: List<FileSnapshotChainUtil.DeltaStep> = emptyList(),
        parent: String? = null,
        entries: List<FileSnapshotChainUtil.SnapshotEntry> = listOf(entry("pkg/a")),
    ) = FileSnapshotChainUtil.SnapshotManifest(
        snapshotId = id,
        dataType = "user",
        createdAt = 1000L,
        parentSnapshotId = parent,
        archivePrefix = "apps/pkg/user",
        compressionType = "TAR",
        base = base,
        deltaSteps = steps,
        entries = entries,
    )

    private fun entry(path: String) = FileSnapshotChainUtil.SnapshotEntry(
        path = path,
        type = FileSnapshotChainUtil.EntryType.FILE,
        size = 1,
        mtime = 1,
        mode = 0x1A4,
        uid = 1000,
        gid = 1000,
        contentSha256 = "a".repeat(64),
        dev = 1,
        inode = 1,
    )

    @Test
    fun `commit uploads parts sidecar manifest then head in order`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar.part.aa", "hello")
        val p2 = tempFile("user.tar.part.bb", "world")
        val object0 = obj("s1_base", "user.tar", p1.name to p1, p2.name to p2)
        val m = manifest("s1", object0)
        val upload = SnapshotCommitCoordinator.UploadObject(object0, mapOf(p1.name to p1, p2.name to p2), "${object0.md5}  user.tar\n")

        val head = coordinator.commit(m, mapOf("s1_base" to upload))

        assertEquals("s1", head.snapshots["user"])
        val remoteOps = store.ops.filter { it.startsWith("upload:") || it.startsWith("write:") || it.startsWith("replace:") }
        assertEquals(
            listOf(
                "upload:/remote/.databackup/objects/s1_base/${p1.name}",
                "upload:/remote/.databackup/objects/s1_base/${p2.name}",
                "write:/remote/.databackup/objects/s1_base/user.tar.md5",
                "write:/remote/.databackup/snapshots/s1.json",
                "replace:/remote/.incremental-head.json",
            ),
            remoteOps,
        )
        assertNotNull(coordinator.readHead())
        assertEquals("s1", coordinator.readManifest("s1")?.snapshotId)
        coordinator.verifyChainObjects(m)
    }

    @Test
    fun `failure before head keeps old head and old snapshot verifiable`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar", "old")
        val o1 = obj("s1_base", "user.tar", p1.name to p1)
        val m1 = manifest("s1", o1)
        coordinator.commit(m1, mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o1, mapOf(p1.name to p1), "${o1.md5}\n")))

        val p2 = tempFile("delta.tar", "new")
        val o2 = obj("s2_delta", "delta.tar", p2.name to p2)
        val m2 = manifest("s2", o1, listOf(FileSnapshotChainUtil.DeltaStep(1, o2, emptyList(), emptyList())), parent = "s1")
        store.failOn = { it.startsWith("replace:") }

        try {
            coordinator.commit(
                m2,
                mapOf("s2_delta" to SnapshotCommitCoordinator.UploadObject(o2, mapOf(p2.name to p2), "${o2.md5}\n")),
            )
            fail("expected commit failure")
        } catch (_: IOException) {
        }

        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
        coordinator.verifyChainObjects(m1)
        assertNotNull(store.files["/remote/.databackup/snapshots/s2.json"])
    }

    @Test
    fun `failure while uploading part does not write manifest or head`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar.part.aa", "one")
        val p2 = tempFile("user.tar.part.bb", "two")
        val o = obj("s1_base", "user.tar", p1.name to p1, p2.name to p2)
        val m = manifest("s1", o)
        store.failOn = { it.contains("/${p2.name}") }

        try {
            coordinator.commit(m, mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o, mapOf(p1.name to p1, p2.name to p2), "${o.md5}\n")))
            fail("expected failure")
        } catch (_: IOException) {
        }

        assertNull(coordinator.readHead())
        assertFalse(store.files.keys.any { it.contains("/snapshots/") })
    }

    @Test
    fun `referenced object with extra file is rejected and never overwritten`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")
        coordinator.commit(manifest("s1", o), mapOf("s1_base" to upload))
        val dir = "/remote/.databackup/objects/s1_base"
        store.files["$dir/extra"] = byteArrayOf(1)
        store.ops.clear()

        try {
            coordinator.commit(manifest("s2", o, parent = "s1"), mapOf("s1_base" to upload))
            fail("expected failure")
        } catch (_: SnapshotStoreException) {
        }

        assertTrue(store.ops.none { it.startsWith("upload:") || it.startsWith("write:") || it.startsWith("replace:") })
        assertTrue(store.files.containsKey("$dir/extra"))
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `unreferenced incomplete object is removed and reuploaded on retry`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar.part.aa", "one")
        val p2 = tempFile("user.tar.part.bb", "two")
        val o = obj("s1_base", "user.tar", p1.name to p1, p2.name to p2)
        val dir = "/remote/.databackup/objects/s1_base"
        store.mkdirsStrict(dir)
        store.files["$dir/${p1.name}"] = "one".toByteArray()
        store.ops.clear()

        coordinator.commit(
            manifest("s1", o),
            mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o, mapOf(p1.name to p1, p2.name to p2), "${o.md5}\n")),
        )

        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
        assertTrue(store.ops.any { it == "deleteDir:$dir" })
        assertEquals(p1.readBytes().toList(), store.files.getValue("$dir/${p1.name}").toList())
        assertEquals(p2.readBytes().toList(), store.files.getValue("$dir/${p2.name}").toList())
        coordinator.verifyRemoteChain("s1")
    }

    @Test
    fun `unreferenced complete object without upload is rejected`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val dir = "/remote/.databackup/objects/s1_base"
        store.mkdirsStrict(dir)
        store.files["$dir/${p.name}"] = p.readBytes()
        store.files["$dir/user.tar.md5"] = "${o.md5}\n".toByteArray()

        try {
            coordinator.commit(manifest("s1", o), emptyMap())
            fail("expected missing upload failure")
        } catch (e: SnapshotStoreException) {
            assertTrue(e.message.orEmpty().contains("Unreferenced remote object"))
        }

        assertNull(coordinator.readHead())
        assertTrue(store.files.containsKey("$dir/${p.name}"))
    }

    @Test
    fun `referenced object with wrong part size is rejected`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")
        coordinator.commit(manifest("s1", o), mapOf("s1_base" to upload))
        val dir = "/remote/.databackup/objects/s1_base"
        store.files["$dir/${p.name}"] = "short".toByteArray()

        try {
            coordinator.commit(manifest("s2", o, parent = "s1"), emptyMap())
            fail("expected failure")
        } catch (_: SnapshotStoreException) {
        }
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `referenced object with same-size corrupt bytes is rejected by remote md5 verification`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "good")
        val o = obj("s1_base", "user.tar", p.name to p)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")
        coordinator.commit(manifest("s1", o), mapOf("s1_base" to upload))
        val dir = "/remote/.databackup/objects/s1_base"
        store.files["$dir/${p.name}"] = "evil".toByteArray()
        store.ops.clear()

        try {
            coordinator.commit(manifest("s2", o, parent = "s1"), emptyMap())
            fail("expected remote content md5 failure")
        } catch (e: SnapshotStoreException) {
            assertTrue(e.message.orEmpty().contains("remote content md5 mismatch"))
        }

        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
        assertTrue(store.ops.none { it.startsWith("deleteDir:") || it.startsWith("write:/remote/.databackup/snapshots/") || it.startsWith("replace:") })
    }

    @Test
    fun `referenced object with wrong md5 sidecar is rejected`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")
        coordinator.commit(manifest("s1", o), mapOf("s1_base" to upload))
        val dir = "/remote/.databackup/objects/s1_base"
        store.files["$dir/user.tar.md5"] = "00000000000000000000000000000000\n".toByteArray()

        try {
            coordinator.commit(manifest("s2", o, parent = "s1"), emptyMap())
            fail("expected sidecar failure")
        } catch (_: SnapshotStoreException) {
        }
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `referenced object with missing part is rejected`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar.part.aa", "one")
        val p2 = tempFile("user.tar.part.bb", "two")
        val o = obj("s1_base", "user.tar", p1.name to p1, p2.name to p2)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p1.name to p1, p2.name to p2), "${o.md5}\n")
        coordinator.commit(manifest("s1", o), mapOf("s1_base" to upload))
        val dir = "/remote/.databackup/objects/s1_base"
        store.files.remove("$dir/${p2.name}")

        try {
            coordinator.commit(manifest("s2", o, parent = "s1"), emptyMap())
            fail("expected missing part failure")
        } catch (_: SnapshotStoreException) {
        }
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `unsorted manifest entries are canonicalized before read-back comparison`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val m = manifest(
            id = "s1",
            base = o,
            entries = listOf(entry("pkg/b"), entry("pkg/a")),
        )

        coordinator.commit(m, mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")))

        val remote = coordinator.readManifest("s1")
        assertNotNull(remote)
        assertEquals(listOf("pkg/a", "pkg/b"), remote!!.entries.map { it.path })
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `reused base object is verified but not uploaded again`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("user.tar", "base")
        val o1 = obj("s1_base", "user.tar", p1.name to p1)
        coordinator.commit(manifest("s1", o1), mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o1, mapOf(p1.name to p1), "${o1.md5}\n")))
        store.ops.clear()

        val p2 = tempFile("delta.tar", "delta")
        val o2 = obj("s2_delta", "delta.tar", p2.name to p2)
        val m2 = manifest("s2", o1, listOf(FileSnapshotChainUtil.DeltaStep(1, o2)), parent = "s1")
        coordinator.commit(
            m2,
            mapOf("s2_delta" to SnapshotCommitCoordinator.UploadObject(o2, mapOf(p2.name to p2), "${o2.md5}\n")),
        )

        assertTrue(store.ops.none { it.contains("upload:/remote/.databackup/objects/s1_base/") })
        assertTrue(store.ops.any { it.contains("upload:/remote/.databackup/objects/s2_delta/") })
        assertEquals("s2", coordinator.readHead()?.snapshots?.get("user"))
        coordinator.verifyChainObjects(m2)
    }

    @Test
    fun `duplicate snapshot id is rejected without changing head`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("user.tar", "data")
        val o = obj("s1_base", "user.tar", p.name to p)
        val m = manifest("s1", o)
        val upload = SnapshotCommitCoordinator.UploadObject(o, mapOf(p.name to p), "${o.md5}\n")
        coordinator.commit(m, mapOf("s1_base" to upload))

        try {
            coordinator.commit(m, mapOf("s1_base" to upload))
            fail("expected failure")
        } catch (_: SnapshotStoreException) {
        }
        assertEquals("s1", coordinator.readHead()?.snapshots?.get("user"))
    }

    @Test
    fun `gc deletes only unreferenced objects and aborts on corrupt manifest`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("base1.tar", "base1")
        val o1 = obj("s1_base", "base1.tar", p1.name to p1)
        coordinator.commit(manifest("s1", o1), mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o1, mapOf(p1.name to p1), "${o1.md5}\n")))
        val p2 = tempFile("base2.tar", "base2")
        val o2 = obj("s2_base", "base2.tar", p2.name to p2)
        coordinator.commit(
            manifest("s2", o2, parent = "s1"),
            mapOf("s2_base" to SnapshotCommitCoordinator.UploadObject(o2, mapOf(p2.name to p2), "${o2.md5}\n")),
        )
        store.mkdirsStrict("/remote/.databackup/objects/orphan")
        store.files["/remote/.databackup/objects/orphan/junk"] = byteArrayOf(1)

        val gc = SnapshotGarbageCollector(store, "/remote")
        val first = gc.collect()
        assertEquals(listOf("orphan"), first.deletedObjectIds)
        assertTrue(first.keptObjectIds.containsAll(listOf("s1_base", "s2_base")))

        // 删除历史 s1 清单后，s1_base 不再被引用，可被 GC 清理。
        store.files.remove("/remote/.databackup/snapshots/s1.json")
        val second = gc.collect()
        assertEquals(listOf("s1_base"), second.deletedObjectIds)
        assertTrue(second.keptObjectIds.contains("s2_base"))

        // 损坏清单必须中止 GC，不能猜测性删除对象。
        store.files["/remote/.databackup/snapshots/s2.json"] = "not-json".toByteArray()
        store.mkdirsStrict("/remote/.databackup/objects/orphan2")
        try {
            gc.collect()
            fail("expected failure")
        } catch (_: SnapshotStoreException) {
        }
        assertTrue(store.dirs.contains("/remote/.databackup/objects/orphan2"))
    }

    @Test
    fun `verifyRemoteChain validates objects from every manifest in the chain`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p1 = tempFile("base.tar", "base")
        val o1 = obj("s1_base", "base.tar", p1.name to p1)
        val p2 = tempFile("delta.tar", "delta")
        val o2 = obj("s2_delta", "delta.tar", p2.name to p2)
        coordinator.commit(manifest("s1", o1), mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o1, mapOf(p1.name to p1), "${o1.md5}\n")))
        coordinator.commit(
            manifest("s2", o1, listOf(FileSnapshotChainUtil.DeltaStep(1, o2)), parent = "s1"),
            mapOf("s2_delta" to SnapshotCommitCoordinator.UploadObject(o2, mapOf(p2.name to p2), "${o2.md5}\n")),
        )
        store.files["/remote/.databackup/objects/s1_base/${p1.name}"] = "evil".toByteArray()

        try {
            coordinator.verifyRemoteChain("s2")
            fail("expected base object verification failure")
        } catch (e: SnapshotStoreException) {
            assertTrue(e.message.orEmpty().contains("s1_base"))
        }
    }

    @Test
    fun `readChain follows parents and detects cycles`() {
        val store = FakeStore()
        val coordinator = SnapshotCommitCoordinator(store, "/remote")
        val p = tempFile("base.tar", "data")
        val o1 = obj("s1_base", "base.tar", p.name to p)
        val o2 = obj("s2_base", "base.tar", p.name to p)
        // 两个不同 id 的对象，避免链内重复引用校验失败。
        val m1 = manifest("s1", o1)
        coordinator.commit(m1, mapOf("s1_base" to SnapshotCommitCoordinator.UploadObject(o1, mapOf(p.name to p), "${o1.md5}\n")))
        val m2 = manifest("s2", o2, parent = "s1")
        coordinator.commit(m2, mapOf("s2_base" to SnapshotCommitCoordinator.UploadObject(o2, mapOf(p.name to p), "${o2.md5}\n")))

        assertEquals(listOf("s1", "s2"), coordinator.readChain("s2").map { it.snapshotId })

        // 制造循环引用，必须报错而不是死循环。
        val cyclic = FileSnapshotChainUtil.serializeManifest(m1.copy(parentSnapshotId = "s2"))
        store.files["/remote/.databackup/snapshots/s1.json"] = cyclic.toByteArray()
        try {
            coordinator.readChain("s2")
            fail("expected cycle failure")
        } catch (_: SnapshotStoreException) {
        }
    }
}
