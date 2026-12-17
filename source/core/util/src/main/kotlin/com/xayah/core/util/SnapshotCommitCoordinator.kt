package com.xayah.core.util

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

class SnapshotStoreException(message: String) : IOException(message)

/**
 * 快照提交协调器。
 *
 * 提交顺序严格固定：
 *   对象分卷 → `.md5` sidecar → 严格核对远端分卷集合/大小/MD5 → snapshot manifest → 最后 head
 *
 * 任一步失败都会抛出异常；在 head 写入前失败时旧 head 完全不受影响。
 * 已存在的对象目录只做严格校验、绝不覆盖（对象不可变）。
 */
class SnapshotCommitCoordinator(
    private val store: SnapshotRemoteStore,
    private val baseDir: String,
) {
    data class UploadObject(
        val `object`: FileSnapshotChainUtil.SnapshotObject,
        /** 分卷文件名 → 本地文件 */
        val partFiles: Map<String, File>,
        /** `.md5` sidecar 文本，允许 `md5sum` 的 `<hash>  <name>` 形式 */
        val md5Text: String,
    )

    private fun join(vararg parts: String): String {
        val head = baseDir.trimEnd('/')
        val tail = parts.joinToString("/") { it.trim('/') }
        return if (head.isEmpty()) tail else "$head/$tail"
    }

    fun headPath(): String = join(FileSnapshotChainUtil.headRelativePath())
    fun manifestPath(snapshotId: String): String = join(FileSnapshotChainUtil.snapshotRelativePath(snapshotId))
    fun objectDir(objectId: String): String = join(FileSnapshotChainUtil.objectRelativePath(objectId))

    /** 严格读取 head；不存在返回 null，存在但损坏则抛异常。 */
    fun readHead(): FileSnapshotChainUtil.SnapshotHead? {
        val path = headPath()
        val text = store.readTextStrict(path) ?: return null
        return FileSnapshotChainUtil.parseHead(text)
            ?: throw SnapshotStoreException("Invalid snapshot head: $path")
    }

    /** 严格读取 manifest；不存在返回 null，存在但损坏则抛异常。 */
    fun readManifest(snapshotId: String): FileSnapshotChainUtil.SnapshotManifest? {
        val path = manifestPath(snapshotId)
        val text = store.readTextStrict(path) ?: return null
        return FileSnapshotChainUtil.parseManifest(text)
            ?: throw SnapshotStoreException("Invalid snapshot manifest: $path")
    }

    /**
     * 从 [snapshotId] 沿 parentSnapshotId 读取完整链，返回按时间顺序（base 最早）排列的清单。
     * 任何缺失、损坏、循环引用都会抛异常。
     */
    fun readChain(snapshotId: String): List<FileSnapshotChainUtil.SnapshotManifest> {
        val reversed = mutableListOf<FileSnapshotChainUtil.SnapshotManifest>()
        val seen = mutableSetOf<String>()
        var current: String? = snapshotId
        while (current != null) {
            if (!seen.add(current)) throw SnapshotStoreException("Snapshot parent cycle at $current")
            val manifest = readManifest(current)
                ?: throw SnapshotStoreException("Missing snapshot manifest: $current")
            reversed += manifest
            current = manifest.parentSnapshotId
        }
        reversed.reverse()
        val dataType = reversed.first().dataType
        reversed.forEach {
            if (it.dataType != dataType) throw SnapshotStoreException("Snapshot chain dataType mismatch: ${it.snapshotId}")
        }
        return reversed
    }

    /**
     * 严格核对远端对象目录：精确文件集合（分卷 + sidecar，无额外文件）、每卷大小、
     * sidecar MD5，并按 manifest 顺序流式读取实际分卷字节重算整体 MD5。
     */
    fun verifyObjectRemote(
        obj: FileSnapshotChainUtil.SnapshotObject,
        compressionType: String,
        onRead: (Long, Long) -> Unit = { _, _ -> },
    ) {
        val dir = objectDir(obj.objectId)
        val entries = store.listEntriesStrict(dir)
            ?: throw SnapshotStoreException("Missing remote object directory: $dir")
        val byName = entries.associateBy { it.name }
        if (byName.size != entries.size) throw SnapshotStoreException("Duplicate remote entries in $dir")
        if (entries.any { it.isDirectory }) throw SnapshotStoreException("Unexpected directory inside object $dir")

        val sidecarName = "${obj.archiveName}.md5"
        val expectedNames = obj.parts.map { it.name }.toSet() + sidecarName
        val actualNames = byName.keys
        if (actualNames != expectedNames) {
            val missing = expectedNames - actualNames
            val extra = actualNames - expectedNames
            throw SnapshotStoreException(
                "Object ${obj.objectId} file set mismatch" +
                    (if (missing.isNotEmpty()) " missing=${missing.sorted()}" else "") +
                    (if (extra.isNotEmpty()) " extra=${extra.sorted()}" else "")
            )
        }
        obj.parts.forEach { part ->
            val actual = byName.getValue(part.name)
            if (actual.isDirectory || actual.size != part.size) {
                throw SnapshotStoreException(
                    "Object ${obj.objectId} part size mismatch: ${part.name} expected=${part.size} actual=${actual.size}"
                )
            }
        }
        val sidecar = byName.getValue(sidecarName)
        if (sidecar.isDirectory || sidecar.size <= 0L) {
            throw SnapshotStoreException("Object ${obj.objectId} md5 sidecar is empty")
        }
        val sidecarText = store.readTextStrict("$dir/$sidecarName")
            ?: throw SnapshotStoreException("Missing md5 sidecar: $dir/$sidecarName")
        val validation = FileSnapshotChainUtil.validateObjectAgainstRemote(
            obj = obj,
            remoteFileSizes = obj.parts.associate { it.name to byName.getValue(it.name).size },
            md5SidecarText = sidecarText,
            compressionType = compressionType,
        )
        if (!validation.ok) {
            throw SnapshotStoreException("Object ${obj.objectId} remote validation failed: ${validation.errors.joinToString("; ")}")
        }

        // sidecar 只是声明值，必须实际读取分卷字节验证内容。MD5 针对“按 manifest 顺序拼接”的
        // 完整逻辑对象计算；逐卷 MD5 无法等价合并，因此使用同一个 MessageDigest 连续喂入。
        val actualMd5 = remoteObjectMd5(dir, obj, onRead)
        if (!actualMd5.equals(obj.md5, ignoreCase = true)) {
            throw SnapshotStoreException(
                "Object ${obj.objectId} remote content md5 mismatch: actual=$actualMd5 expected=${obj.md5}"
            )
        }
    }

    private fun remoteObjectMd5(
        dir: String,
        obj: FileSnapshotChainUtil.SnapshotObject,
        onRead: (Long, Long) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(64 * 1024)
        var totalRead = 0L
        obj.parts.forEach { part ->
            val path = "$dir/${part.name}"
            val input = store.openInputStreamStrict(path)
                ?: throw SnapshotStoreException("Missing remote object part: $path")
            var partRead = 0L
            input.use { stream ->
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    digest.update(buffer, 0, read)
                    partRead += read
                    totalRead += read
                    onRead(totalRead, obj.totalSize)
                }
            }
            if (partRead != part.size) {
                throw SnapshotStoreException(
                    "Object ${obj.objectId} remote part read mismatch: ${part.name} expected=${part.size} actual=$partRead"
                )
            }
        }
        if (totalRead != obj.totalSize) {
            throw SnapshotStoreException(
                "Object ${obj.objectId} remote total read mismatch: expected=${obj.totalSize} actual=$totalRead"
            )
        }
        return hex(digest.digest())
    }

    /** 严格读取 snapshots 目录下全部清单；目录不存在返回空列表，任何异常条目或坏清单都抛错。 */
    private fun readAllManifests(): List<FileSnapshotChainUtil.SnapshotManifest> {
        val dir = join(FileSnapshotChainUtil.SNAPSHOTS_DIR)
        val entries = store.listEntriesStrict(dir) ?: return emptyList()
        return entries.map { entry ->
            if (entry.isDirectory || !entry.name.endsWith(".json")) {
                throw SnapshotStoreException("Unexpected entry in snapshots dir: ${entry.name}")
            }
            val id = entry.name.removeSuffix(".json")
            val path = "$dir/${entry.name}"
            val text = store.readTextStrict(path)
                ?: throw SnapshotStoreException("Snapshot manifest vanished: $path")
            val manifest = FileSnapshotChainUtil.parseManifest(text)
                ?: throw SnapshotStoreException("Invalid snapshot manifest: $path")
            if (manifest.snapshotId != id) {
                throw SnapshotStoreException("Snapshot manifest id mismatch: $path")
            }
            val validation = FileSnapshotChainUtil.validateManifest(manifest)
            if (!validation.ok) {
                throw SnapshotStoreException("Invalid manifest $path: ${validation.errors.joinToString("; ")}")
            }
            manifest
        }
    }

    private fun verifyManifestObjects(manifest: FileSnapshotChainUtil.SnapshotManifest) {
        val validation = FileSnapshotChainUtil.validateManifest(manifest)
        if (!validation.ok) throw SnapshotStoreException("Invalid manifest: ${validation.errors.joinToString("; ")}")
        val objects = buildList {
            add(manifest.base)
            manifest.deltaSteps.forEach { step -> step.`object`?.let { add(it) } }
        }
        objects.forEach { verifyObjectRemote(it, manifest.compressionType) }
    }

    /** 从最新 snapshotId 读取整条 parent 链，并逐份校验清单及其全部对象。 */
    fun verifyRemoteChain(snapshotId: String) {
        val chain = readChain(snapshotId)
        chain.forEach { manifest ->
            verifyManifestObjects(manifest)
        }
    }

    /**
     * 校验整条 manifest 链引用的所有对象在远端都完整存在且严格匹配。
     * 若清单已提交，则从该 snapshotId 沿 parent 读取完整链，避免只验证最新一份而漏掉历史基础包。
     */
    fun verifyChainObjects(manifest: FileSnapshotChainUtil.SnapshotManifest) {
        val validation = FileSnapshotChainUtil.validateManifest(manifest)
        if (!validation.ok) throw SnapshotStoreException("Invalid manifest: ${validation.errors.joinToString("; ")}")
        if (readManifest(manifest.snapshotId) != null) {
            verifyRemoteChain(manifest.snapshotId)
        } else {
            verifyManifestObjects(manifest)
        }
    }

    /**
     * 提交一个新快照。
     *
     * [uploads] 需要包含 manifest 链中所有尚不存在于远端的对象；已存在的对象会被严格校验并复用，
     * 不会再次上传。成功后返回新的 head；任何失败都会抛出，且 head 在最后一步之前不会改变。
     */
    fun commit(
        manifest: FileSnapshotChainUtil.SnapshotManifest,
        uploads: Map<String, UploadObject>,
        onProgress: (String) -> Unit = {},
    ): FileSnapshotChainUtil.SnapshotHead = synchronized(SNAPSHOT_STORE_LOCK) {
        val validation = FileSnapshotChainUtil.validateManifest(manifest)
        if (!validation.ok) throw SnapshotStoreException("Invalid manifest: ${validation.errors.joinToString("; ")}")
        // 回读比较必须使用规范化后的清单：serializeManifest 会排序 entries/tombstones/moves，
        // 调用方传入顺序不同并不代表远端内容不同。
        val canonicalManifest = FileSnapshotChainUtil.parseManifest(FileSnapshotChainUtil.serializeManifest(manifest))
            ?: throw SnapshotStoreException("Invalid manifest after canonicalization")

        val objects = buildList {
            add(manifest.base)
            manifest.deltaSteps.forEach { step -> step.`object`?.let { add(it) } }
        }
        // 先严格确认父链完整，避免在坏链上继续追加新清单。
        manifest.parentSnapshotId?.let { verifyRemoteChain(it) }

        // 只有已被任意历史清单引用的对象才允许按不可变对象复用；
        // 未被引用的残留目录可能是上次上传中断留下的半成品，不能直接复用或静默跳过。
        val referencedObjectIds = FileSnapshotChainUtil.referencedObjectIds(readAllManifests())
        objects.forEach { obj ->
            val dir = objectDir(obj.objectId)
            val existing = store.listEntriesStrict(dir)
            when {
                existing == null -> {
                    val upload = uploads[obj.objectId]
                        ?: throw SnapshotStoreException("Missing local upload for object ${obj.objectId}")
                    uploadObject(manifest, obj, upload, onProgress)
                }
                obj.objectId in referencedObjectIds -> {
                    onProgress("Reuse referenced object ${obj.objectId}")
                    verifyObjectRemote(obj, manifest.compressionType)
                }
                else -> {
                    val upload = uploads[obj.objectId]
                        ?: throw SnapshotStoreException(
                            "Unreferenced remote object exists but no upload was provided: ${obj.objectId}"
                        )
                    onProgress("Removing unreferenced stale object ${obj.objectId}")
                    store.deleteDirRecursivelyStrict(dir)
                    uploadObject(manifest, obj, upload, onProgress)
                }
            }
        }

        // 再次核对整条链，避免上传过程中远端被外部修改。
        objects.forEach { verifyObjectRemote(it, manifest.compressionType) }

        val manifestRemotePath = manifestPath(manifest.snapshotId)
        if (store.existsStrict(manifestRemotePath)) {
            throw SnapshotStoreException("Snapshot manifest already exists: $manifestRemotePath")
        }
        val manifestText = FileSnapshotChainUtil.serializeManifest(canonicalManifest)
        store.writeNewTextStrict(manifestRemotePath, manifestText)
        val manifestReadBack = store.readTextStrict(manifestRemotePath)
            ?: throw SnapshotStoreException("Manifest disappeared after write: $manifestRemotePath")
        val parsed = FileSnapshotChainUtil.parseManifest(manifestReadBack)
            ?: throw SnapshotStoreException("Manifest unreadable after write: $manifestRemotePath")
        if (parsed != canonicalManifest) throw SnapshotStoreException("Manifest read-back mismatch: $manifestRemotePath")
        onProgress("Committed manifest ${manifest.snapshotId}")

        val oldHead = readHead()
        val newHead = FileSnapshotChainUtil.SnapshotHead(
            schemaVersion = FileSnapshotChainUtil.SCHEMA_VERSION,
            snapshots = (oldHead?.snapshots ?: emptyMap()) + (manifest.dataType to manifest.snapshotId),
        )
        val headValidation = FileSnapshotChainUtil.validateHead(newHead)
        if (!headValidation.ok) throw SnapshotStoreException("Invalid head: ${headValidation.errors.joinToString("; ")}")
        store.replaceTextStrict(headPath(), FileSnapshotChainUtil.serializeHead(newHead))
        val headReadBack = readHead()
            ?: throw SnapshotStoreException("Head missing after write: ${headPath()}")
        if (headReadBack.snapshots[manifest.dataType] != manifest.snapshotId) {
            throw SnapshotStoreException("Head read-back mismatch for dataType=${manifest.dataType}")
        }
        onProgress("Committed head -> ${manifest.snapshotId}")
        newHead
    }

    private fun uploadObject(
        manifest: FileSnapshotChainUtil.SnapshotManifest,
        obj: FileSnapshotChainUtil.SnapshotObject,
        upload: UploadObject,
        onProgress: (String) -> Unit,
    ) {
        if (upload.`object`.objectId != obj.objectId) {
            throw SnapshotStoreException("Upload objectId mismatch: ${upload.`object`.objectId} vs ${obj.objectId}")
        }
        val expectedNames = obj.parts.map { it.name }.toSet()
        if (upload.partFiles.keys != expectedNames) {
            throw SnapshotStoreException("Local part set mismatch for ${obj.objectId}")
        }
        val orderedFiles = obj.parts.map { part ->
            val file = upload.partFiles.getValue(part.name)
            if (!file.isFile) throw SnapshotStoreException("Missing local part: ${file.path}")
            if (file.length() != part.size) {
                throw SnapshotStoreException("Local part size mismatch: ${part.name} expected=${part.size} actual=${file.length()}")
            }
            file
        }
        val localMd5 = combinedMd5(orderedFiles)
        if (!localMd5.equals(obj.md5, ignoreCase = true)) {
            throw SnapshotStoreException("Local object md5 mismatch for ${obj.objectId}: $localMd5 != ${obj.md5}")
        }
        val sidecarMd5 = FileSnapshotChainUtil.md5Token(upload.md5Text)
        if (sidecarMd5 == null || !sidecarMd5.equals(obj.md5, ignoreCase = true)) {
            throw SnapshotStoreException("Local md5 sidecar mismatch for ${obj.objectId}")
        }

        val dir = objectDir(obj.objectId)
        store.mkdirsStrict(dir)
        obj.parts.forEachIndexed { index, part ->
            onProgress("Uploading ${obj.objectId} ${index + 1}/${obj.parts.size}: ${part.name}")
            store.uploadNewFileStrict(upload.partFiles.getValue(part.name), dir)
        }
        val sidecarPath = "$dir/${obj.archiveName}.md5"
        onProgress("Uploading ${obj.objectId} md5 sidecar")
        store.writeNewTextStrict(sidecarPath, upload.md5Text)

        verifyObjectRemote(obj, manifest.compressionType)
        onProgress("Verified object ${obj.objectId}")
    }

    companion object {
        internal val SNAPSHOT_STORE_LOCK = Any()

        /** 按顺序拼接分卷并流式计算 MD5（等价于完整归档的 MD5，不生成合并文件）。 */
        fun combinedMd5(files: List<File>): String {
            val digest = MessageDigest.getInstance("MD5")
            val buffer = ByteArray(64 * 1024)
            files.forEach { file ->
                FileInputStream(file).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                    }
                }
            }
            return hex(digest.digest())
        }

        private fun hex(bytes: ByteArray): String {
            val out = StringBuilder(bytes.size * 2)
            val digits = "0123456789abcdef"
            bytes.forEach { b ->
                out.append(digits[(b.toInt() shr 4) and 0xF])
                out.append(digits[b.toInt() and 0xF])
            }
            return out.toString()
        }
    }
}

/**
 * 引用计数 GC：只有未被任何快照清单引用的对象目录才会被删除。
 * 任一清单缺失/损坏、head 指向不存在清单、对象目录出现异常条目时都会中止 GC，绝不猜测性删除。
 */
class SnapshotGarbageCollector(
    private val store: SnapshotRemoteStore,
    private val baseDir: String,
) {
    data class Result(
        val deletedObjectIds: List<String>,
        val keptObjectIds: List<String>,
        val referencedObjectIds: Set<String>,
    )

    private fun join(vararg parts: String): String {
        val head = baseDir.trimEnd('/')
        val tail = parts.joinToString("/") { it.trim('/') }
        return if (head.isEmpty()) tail else "$head/$tail"
    }

    private fun snapshotsDir(): String = join(FileSnapshotChainUtil.SNAPSHOTS_DIR)
    private fun objectsDir(): String = join(FileSnapshotChainUtil.OBJECTS_DIR)
    private fun headPath(): String = join(FileSnapshotChainUtil.headRelativePath())

    fun collect(): Result = synchronized(SnapshotCommitCoordinator.SNAPSHOT_STORE_LOCK) {
        val manifests = mutableListOf<FileSnapshotChainUtil.SnapshotManifest>()
        val snapshotEntries = store.listEntriesStrict(snapshotsDir())
        if (snapshotEntries != null) {
            snapshotEntries.forEach { entry ->
                if (entry.isDirectory || !entry.name.endsWith(".json")) {
                    throw SnapshotStoreException("Unexpected entry in snapshots dir: ${entry.name}")
                }
                val id = entry.name.removeSuffix(".json")
                val path = "${snapshotsDir()}/${entry.name}"
                val text = store.readTextStrict(path)
                    ?: throw SnapshotStoreException("Snapshot manifest vanished: $path")
                val manifest = FileSnapshotChainUtil.parseManifest(text)
                    ?: throw SnapshotStoreException("Corrupt snapshot manifest, abort GC: $path")
                if (manifest.snapshotId != id) throw SnapshotStoreException("Snapshot manifest id mismatch: $path")
                manifests += manifest
            }
        }

        val headText = store.readTextStrict(headPath())
        if (headText != null) {
            val head = FileSnapshotChainUtil.parseHead(headText)
                ?: throw SnapshotStoreException("Corrupt head, abort GC")
            val known = manifests.map { it.snapshotId }.toSet()
            head.snapshots.forEach { (type, id) ->
                if (id !in known) throw SnapshotStoreException("Head references missing manifest for $type -> $id, abort GC")
            }
        }

        val objectEntries = store.listEntriesStrict(objectsDir())
        val allObjectIds = objectEntries?.map { entry ->
            if (!entry.isDirectory) throw SnapshotStoreException("Unexpected file in objects dir: ${entry.name}")
            entry.name
        }.orEmpty()

        val referenced = FileSnapshotChainUtil.referencedObjectIds(manifests)
        val unreferenced = FileSnapshotChainUtil.unreferencedObjects(allObjectIds, manifests).sorted()
        unreferenced.forEach { id ->
            store.deleteDirRecursivelyStrict(join(FileSnapshotChainUtil.objectRelativePath(id)))
        }
        Result(
            deletedObjectIds = unreferenced,
            keptObjectIds = (allObjectIds.toSet() - unreferenced.toSet()).sorted(),
            referencedObjectIds = referenced,
        )
    }
}
