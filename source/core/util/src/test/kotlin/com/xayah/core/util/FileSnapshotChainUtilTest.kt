package com.xayah.core.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileSnapshotChainUtilTest {
    private fun file(
        path: String,
        size: Long = 10,
        mtime: Long = 100,
        mode: Int = 0x1A4,
        uid: Int = 1000,
        gid: Int = 1000,
        contentSha256: String = "a".repeat(64),
        dev: Long = 1,
        inode: Long = 1,
    ) = FileSnapshotChainUtil.SnapshotEntry(
        path = path,
        type = FileSnapshotChainUtil.EntryType.FILE,
        size = size,
        mtime = mtime,
        mode = mode,
        uid = uid,
        gid = gid,
        contentSha256 = contentSha256,
        dev = dev,
        inode = inode,
    )

    private fun dir(path: String, mtime: Long = 100, mode: Int = 0x1ED, uid: Int = 1000, gid: Int = 1000, dev: Long = 1, inode: Long = 2) =
        FileSnapshotChainUtil.SnapshotEntry(
            path = path,
            type = FileSnapshotChainUtil.EntryType.DIR,
            mtime = mtime,
            mode = mode,
            uid = uid,
            gid = gid,
            dev = dev,
            inode = inode,
        )

    private fun obj(
        id: String = "s1_base",
        archiveName: String = "user.tar.zst",
        md5: String = "a".repeat(32),
        total: Long = 100,
        parts: List<FileSnapshotChainUtil.ObjectPart> = listOf(FileSnapshotChainUtil.ObjectPart(archiveName, total)),
    ) = FileSnapshotChainUtil.SnapshotObject(id, archiveName, md5, total, parts)

    private fun manifest(
        id: String = "s1",
        base: FileSnapshotChainUtil.SnapshotObject = obj(),
        steps: List<FileSnapshotChainUtil.DeltaStep> = emptyList(),
        entries: List<FileSnapshotChainUtil.SnapshotEntry> = listOf(file("pkg/a")),
    ) = FileSnapshotChainUtil.SnapshotManifest(
        snapshotId = id,
        dataType = "user",
        createdAt = 1234L,
        archivePrefix = "apps/pkg/user_0",
        compressionType = "ZSTD",
        base = base,
        deltaSteps = steps,
        entries = entries,
    )

    @Test
    fun `diff detects added modified deleted rename and permission or owner only`() {
        val previous = listOf(
            dir("pkg", inode = 10),
            file("pkg/same", inode = 11),
            file("pkg/chmod", inode = 12),
            file("pkg/chown", inode = 13),
            file("pkg/modified", size = 10, inode = 14),
            file("pkg/renamed-old", inode = 15),
            file("pkg/deleted", inode = 16),
        )
        val current = listOf(
            dir("pkg", inode = 10),
            file("pkg/same", inode = 11),
            file("pkg/chmod", mode = 0x180, inode = 12),
            file("pkg/chown", uid = 2000, gid = 2001, inode = 13),
            file("pkg/modified", size = 11, inode = 14),
            file("pkg/renamed-new", inode = 15),
            file("pkg/added", inode = 17),
        )

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertEquals(listOf("pkg/added", "pkg/modified"), diff.packedEntries.map { it.path })
        assertEquals(listOf("pkg/renamed-old" to "pkg/renamed-new"), diff.moves.map { it.from to it.to })
        assertEquals(listOf("pkg/deleted"), diff.tombstones)
        assertEquals(listOf("pkg/chmod", "pkg/chown"), diff.metadataOnlyPaths)
        assertEquals(listOf("pkg/added"), diff.addedPaths)
        assertEquals(listOf("pkg/modified"), diff.changedPaths)
        assertEquals(listOf("pkg/deleted"), diff.deletedPaths)
        assertEquals(listOf("pkg/renamed-new"), diff.renamedToPaths)
        assertEquals(listOf("pkg", "pkg/same"), diff.unchangedPaths)
    }

    @Test
    fun `same size same mtime different sha256 is detected as content change`() {
        val previous = listOf(file("pkg/a", size = 10, mtime = 100, contentSha256 = "a".repeat(64), inode = 42))
        val current = listOf(file("pkg/a", size = 10, mtime = 100, contentSha256 = "b".repeat(64), inode = 42))

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertEquals(listOf("pkg/a"), diff.packedEntries.map { it.path })
        assertEquals(listOf("pkg/a"), diff.changedPaths)
        assertTrue(diff.metadataOnlyPaths.isEmpty())
        assertTrue(diff.unchangedPaths.isEmpty())
    }

    @Test
    fun `mtime only change with same sha256 is metadata only and not packed`() {
        val previous = listOf(file("pkg/a", size = 10, mtime = 100, contentSha256 = "c".repeat(64), inode = 42))
        val current = listOf(file("pkg/a", size = 10, mtime = 200, contentSha256 = "c".repeat(64), inode = 42))

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertTrue(diff.packedEntries.isEmpty())
        assertEquals(listOf("pkg/a"), diff.metadataOnlyPaths)
        assertTrue(diff.changedPaths.isEmpty())
    }

    @Test
    fun `rename with modified content produces move plus packed new path`() {
        val previous = listOf(file("pkg/old", size = 10, inode = 42))
        val current = listOf(file("pkg/new", size = 20, inode = 42))

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertEquals(listOf(FileSnapshotChainUtil.SnapshotMove("pkg/old", "pkg/new")), diff.moves)
        assertEquals(listOf("pkg/new"), diff.packedEntries.map { it.path })
        assertTrue(diff.tombstones.isEmpty())
    }

    @Test
    fun `directory rename is represented as move without packing directory`() {
        val previous = listOf(dir("pkg/old", inode = 30), file("pkg/old/a", inode = 31))
        val current = listOf(dir("pkg/new", inode = 30), file("pkg/new/a", inode = 31))

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertEquals(listOf("pkg/old" to "pkg/new", "pkg/old/a" to "pkg/new/a"), diff.moves.map { it.from to it.to })
        assertTrue(diff.packedEntries.isEmpty())
        assertTrue(diff.tombstones.isEmpty())
    }

    @Test
    fun `same path type change tombstones old node and packs new file`() {
        val previous = listOf(dir("pkg/a", inode = 1))
        val current = listOf(file("pkg/a", inode = 2))

        val diff = FileSnapshotChainUtil.diff(previous, current)

        assertEquals(listOf("pkg/a"), diff.tombstones)
        assertEquals(listOf("pkg/a"), diff.packedEntries.map { it.path })
    }

    @Test
    fun `apply move then tombstone preserves semantics`() {
        val paths = setOf("pkg/old/a", "pkg/old/b", "pkg/keep")
        val result = FileSnapshotChainUtil.applyPathOperations(
            paths = paths,
            moves = listOf(FileSnapshotChainUtil.SnapshotMove("pkg/old", "pkg/new")),
            tombstones = listOf("pkg/new/b", "pkg/keep"),
        )

        assertEquals(setOf("pkg/new/a"), result)
    }

    @Test
    fun `full fingerprint includes mode uid and gid while content fingerprint does not`() {
        val a = file("pkg/a")
        val b = a.copy(mode = 0x180, uid = 2000, gid = 2001)
        assertEquals(FileSnapshotChainUtil.contentFingerprint(a), FileSnapshotChainUtil.contentFingerprint(b))
        assertFalse(FileSnapshotChainUtil.fullFingerprint(a) == FileSnapshotChainUtil.fullFingerprint(b))
    }

    @Test
    fun `manifest round trip and strict parse reject corruption`() {
        val delta = obj(
            id = "s1_delta_1",
            archiveName = "user.delta.s1.tar.zst",
            md5 = "b".repeat(32),
            total = 60,
            parts = listOf(
                FileSnapshotChainUtil.ObjectPart("user.delta.s1.tar.zst.part.aaa", 40),
                FileSnapshotChainUtil.ObjectPart("user.delta.s1.tar.zst.part.aab", 20),
            ),
        )
        val original = manifest(
            steps = listOf(
                FileSnapshotChainUtil.DeltaStep(
                    sequence = 1,
                    `object` = delta,
                    tombstones = listOf("pkg/deleted"),
                    moves = listOf(FileSnapshotChainUtil.SnapshotMove("pkg/old", "pkg/new")),
                )
            ),
        )
        val json = FileSnapshotChainUtil.serializeManifest(original)
        assertEquals(original.copy(entries = original.entries.sortedBy { it.path }), FileSnapshotChainUtil.parseManifest(json))

        assertNull(FileSnapshotChainUtil.parseManifest(null))
        assertNull(FileSnapshotChainUtil.parseManifest("garbage"))
        assertNull(FileSnapshotChainUtil.parseManifest(json.replace("\"schemaVersion\":1", "\"schemaVersion\":2")))
        assertNull(FileSnapshotChainUtil.parseManifest(json.replace("\"md5\":\"${"a".repeat(32)}\"", "\"md5\":\"bad\"")))
        assertNull(FileSnapshotChainUtil.parseManifest(json.replace("\"path\":\"pkg/a\"", "\"path\":\"../escape\"")))
        assertNull(FileSnapshotChainUtil.parseManifest(json.replace("\"totalSize\":100", "\"totalSize\":101")))
    }

    @Test
    fun `manifest round trip preserves content sha256 and rejects invalid hash placement`() {
        val entry = file("pkg/a", contentSha256 = "0123456789abcdef".repeat(4))
        val original = manifest(entries = listOf(entry))
        val json = FileSnapshotChainUtil.serializeManifest(original)

        assertTrue(json.contains("\"contentSha256\":\"${"0123456789abcdef".repeat(4)}\""))
        assertEquals(entry, FileSnapshotChainUtil.parseManifest(json)?.entries?.single())

        assertNull(FileSnapshotChainUtil.parseManifest(FileSnapshotChainUtil.serializeManifest(manifest(entries = listOf(entry.copy(contentSha256 = null))))))
        assertNull(FileSnapshotChainUtil.parseManifest(FileSnapshotChainUtil.serializeManifest(manifest(entries = listOf(entry.copy(contentSha256 = "ABC"))))))
        assertNull(FileSnapshotChainUtil.parseManifest(FileSnapshotChainUtil.serializeManifest(manifest(entries = listOf(entry.copy(contentSha256 = "A".repeat(64)))))))
        assertNull(FileSnapshotChainUtil.parseManifest(FileSnapshotChainUtil.serializeManifest(manifest(entries = listOf(dir("pkg").copy(contentSha256 = "a".repeat(64)))))))
        assertNull(
            FileSnapshotChainUtil.parseManifest(
                FileSnapshotChainUtil.serializeManifest(
                    manifest(
                        entries = listOf(
                            FileSnapshotChainUtil.SnapshotEntry(
                                path = "pkg/link",
                                type = FileSnapshotChainUtil.EntryType.SYMLINK,
                                symlinkTarget = "pkg/a",
                                contentSha256 = "a".repeat(64),
                            )
                        )
                    )
                )
            )
        )
    }

    @Test
    fun `head round trip and validation`() {
        val head = FileSnapshotChainUtil.SnapshotHead(snapshots = mapOf("user" to "s1", "data" to "s2"))
        val parsed = FileSnapshotChainUtil.parseHead(FileSnapshotChainUtil.serializeHead(head))
        assertEquals(head, parsed)
        assertNull(FileSnapshotChainUtil.parseHead("{}"))
        assertNull(FileSnapshotChainUtil.parseHead("""{"schemaVersion":1,"snapshots":{"user":"../bad"}}"""))
    }

    @Test
    fun `remote object validation catches missing part wrong size and bad md5`() {
        val objectValue = obj(
            id = "s1_base",
            total = 100,
            parts = listOf(
                FileSnapshotChainUtil.ObjectPart("user.tar.zst.part.aaa", 60),
                FileSnapshotChainUtil.ObjectPart("user.tar.zst.part.aab", 40),
            ),
        )
        val goodSizes = mapOf("user.tar.zst.part.aaa" to 60L, "user.tar.zst.part.aab" to 40L)
        assertTrue(FileSnapshotChainUtil.validateObjectAgainstRemote(objectValue, goodSizes, "${objectValue.md5}  user.tar.zst", "ZSTD").ok)

        val missing = FileSnapshotChainUtil.validateObjectAgainstRemote(objectValue, mapOf("user.tar.zst.part.aaa" to 60L), objectValue.md5, "ZSTD")
        assertFalse(missing.ok)
        assertTrue(missing.errors.any { it.contains("missing parts") })

        val wrongSize = FileSnapshotChainUtil.validateObjectAgainstRemote(objectValue, goodSizes + ("user.tar.zst.part.aab" to 39L), objectValue.md5, "ZSTD")
        assertFalse(wrongSize.ok)
        assertTrue(wrongSize.errors.any { it.contains("part size mismatch") })

        val badMd5 = FileSnapshotChainUtil.validateObjectAgainstRemote(objectValue, goodSizes, "0".repeat(32), "ZSTD")
        assertFalse(badMd5.ok)
        assertTrue(badMd5.errors.any { it.contains("md5 sidecar mismatch") })
    }

    @Test
    fun `gc keeps objects referenced by any historical snapshot`() {
        val base = obj(id = "base")
        val delta = obj(id = "delta", archiveName = "user.delta.tar.zst", md5 = "b".repeat(32))
        val oldSnapshot = manifest(id = "old", base = base)
        val newSnapshot = manifest(
            id = "new",
            base = base,
            steps = listOf(FileSnapshotChainUtil.DeltaStep(sequence = 1, `object` = delta)),
        )

        assertEquals(setOf("delta", "base"), FileSnapshotChainUtil.referencedObjectIds(listOf(oldSnapshot, newSnapshot)))
        assertEquals(setOf("orphan"), FileSnapshotChainUtil.unreferencedObjects(listOf("base", "delta", "orphan"), listOf(oldSnapshot, newSnapshot)))
        assertTrue(FileSnapshotChainUtil.unreferencedObjects(listOf("base"), listOf(oldSnapshot)).isEmpty())
    }

    @Test
    fun `rebase threshold supports count and bytes`() {
        assertFalse(FileSnapshotChainUtil.shouldRebase(1, 100, 3, 1000))
        assertTrue(FileSnapshotChainUtil.shouldRebase(3, 100, 3, 1000))
        assertTrue(FileSnapshotChainUtil.shouldRebase(1, 1000, 3, 1000))
        assertFalse(FileSnapshotChainUtil.shouldRebase(99, 9999, 0, 0))
    }

    @Test
    fun `object paths are immutable layout under databackup root`() {
        assertEquals(".databackup/objects/s1_base", FileSnapshotChainUtil.objectRelativePath("s1_base"))
        assertEquals(".databackup/snapshots/s1.json", FileSnapshotChainUtil.snapshotRelativePath("s1"))
        assertEquals(".incremental-head.json", FileSnapshotChainUtil.headRelativePath())
        assertNotNull(FileSnapshotChainUtil.md5Token("${"A".repeat(32)}  user.tar.zst"))
        assertNull(FileSnapshotChainUtil.md5Token("not-md5"))
    }
}
