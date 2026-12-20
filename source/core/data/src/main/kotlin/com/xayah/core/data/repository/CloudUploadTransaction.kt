package com.xayah.core.data.repository

import com.xayah.core.network.client.CloudClient
import com.xayah.core.util.SplitUtil
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

/** Publishes one archive and its checksum only after every upload has completed. */
internal object CloudUploadTransaction {
    // All callers share cloud paths. Serialize publication and upload within this process.
    private val mutex = Mutex()

    suspend fun replace(
        client: CloudClient,
        directory: String,
        archiveName: String,
        names: List<String>,
        upload: suspend (stagingDirectory: String) -> Unit,
        onCleanupFailure: (String) -> Unit,
    ) = mutex.withLock {
        val staging = "$directory/.upload-${UUID.randomUUID()}"
        val previous = "$staging/previous"
        val movedOld = mutableListOf<String>()
        val published = mutableListOf<String>()
        var rollbackComplete = true
        try {
            client.mkdirRecursively(previous)
            upload(staging)
            val staged = client.listFiles(staging).files.map { it.name }.toSet()
            if (staged != names.toSet()) throw IOException("Incomplete staged archive: $archiveName")
            val oldNames = client.listFiles(directory).files.map { it.name }.filter {
                it == archiveName || it == "$archiveName.md5" || SplitUtil.isPartOf(it, archiveName)
            }
            for (name in oldNames) {
                // Record intent first: a server can complete a MOVE before the response is lost.
                movedOld += name
                client.renameTo("$directory/$name", "$previous/$name")
            }
            for (name in names) {
                published += name
                client.renameTo("$staging/$name", "$directory/$name")
            }
            val actual = client.listFiles(directory).files.map { it.name }.filter {
                it == archiveName || it == "$archiveName.md5" || SplitUtil.isPartOf(it, archiveName)
            }
            if (actual.toSet() != names.toSet()) throw IOException("Incomplete publication: $archiveName")
        } catch (failure: Throwable) {
            // These synchronous operations also run when the coroutine was cancelled.
            for (name in published.asReversed()) {
                try {
                    if (client.exists("$directory/$name")) client.deleteFile("$directory/$name")
                } catch (rollbackFailure: Throwable) {
                    rollbackComplete = false
                    failure.addSuppressed(rollbackFailure)
                }
            }
            for (name in movedOld.asReversed()) {
                try {
                    if (client.exists("$previous/$name")) {
                        client.renameTo("$previous/$name", "$directory/$name")
                    } else if (!client.exists("$directory/$name")) {
                        throw IOException("Cannot locate previous archive: $name")
                    }
                } catch (rollbackFailure: Throwable) {
                    rollbackComplete = false
                    failure.addSuppressed(rollbackFailure)
                }
            }
            if (!rollbackComplete) {
                throw IOException("Upload failed; recovery files retained at $previous", failure)
            }
            throw failure
        } finally {
            if (rollbackComplete) {
                runCatching { client.deleteRecursively(staging) }
                    .onFailure { onCleanupFailure("Failed to remove upload staging directory $staging: ${it.message}") }
            }
        }
    }
}
