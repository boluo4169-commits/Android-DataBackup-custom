package com.xayah.core.network.client

import com.xayah.core.network.io.CountingFileRequestBody
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One invocation owns one file or volume. Never infer success from a previous backup's size. */
internal class WebDAVUploader(
    base: OkHttpClient,
    private val log: (String) -> Unit,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    // Do not inherit an idle DAV metadata connection, or replay a PUT behind the retry counter.
    private val http = base.newBuilder()
        .readTimeout(15, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .build()

    suspend fun upload(
        file: File,
        url: String,
        authorization: String,
        remoteSize: () -> Long,
        onUploading: (Long, Long) -> Unit,
    ) {
        val total = file.length()
        if (!file.isFile || total <= 0) throw IOException("Missing or empty upload: ${file.name}")
        var sent = 0L
        val body = CountingFileRequestBody(file, null) { written, _ ->
            sent = written
            onUploading(written, total)
        }
        val request = Request.Builder().url(url).put(body)
            .header("Authorization", authorization).build()
        var verifying = false
        var retries = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                if (!verifying) {
                    if (file.length() != total) throw IOException("File changed during upload: ${file.name}")
                    sent = 0
                    log("PUT ${file.name} attempt=${retries + 1} bytes=$total")
                    http.newCall(request).awaitPut()
                    verifying = true
                }
                currentCoroutineContext().ensureActive()
                val size = remoteSize()
                currentCoroutineContext().ensureActive()
                // A missing getcontentlength is distinct from a reported zero-byte file.
                if (size < 0) {
                    log("PUT ${file.name} accepted, server did not report a length")
                } else if (size != total) {
                    throw SizeMismatch(size, total)
                } else {
                    log("PUT ${file.name} verified bytes=$size retries=$retries")
                }
                return
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                val stage = when {
                    verifying -> "verify"
                    sent == total -> "response"
                    else -> "write"
                }
                val reason = when (e) {
                    is HttpError -> "HTTP ${e.status}"
                    is SizeMismatch -> e.message
                    else -> e.javaClass.simpleName
                }
                val next = backoffMs.getOrNull(retries)
                if (next == null || !e.isTransient(verifying) || (e is HttpError && e.retryAfter > 120)) {
                    log("Failed ${file.name} stage=$stage sent=$sent/$total $reason retries=$retries")
                    throw e
                }
                // A failed metadata query only needs a new query. Rewrite a confirmed short file.
                if (e is SizeMismatch) verifying = false
                val waitMs = maxOf(next, ((e as? HttpError)?.retryAfter ?: 0L) * 1000L)
                retries++
                log("Retry ${file.name} stage=$stage sent=$sent/$total $reason retry=$retries/${backoffMs.size} delayMs=$waitMs")
                pause(waitMs)
            }
        }
    }

    private suspend fun Call.awaitPut() = suspendCancellableCoroutine<Unit> { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val failure = response.use {
                    if (it.isSuccessful) null
                    else HttpError(it.code, it.header("Retry-After")?.toLongOrNull() ?: 0)
                }
                if (failure == null) continuation.resume(Unit)
                else continuation.resumeWithException(failure)
            }
        })
    }

    internal class HttpError(val status: Int, val retryAfter: Long = 0) : IOException("Upload failed: HTTP $status")
    private class SizeMismatch(actual: Long, expected: Long) :
        IOException("Remote file size mismatch after upload: $actual/$expected bytes")

    private fun IOException.isTransient(verifying: Boolean): Boolean = when (this) {
        is HttpError -> status in retryableStatus || (verifying && status == 404)
        is SocketTimeoutException, is SocketException, is UnknownHostException, is EOFException, is SizeMismatch -> true
        else -> cause is EOFException || message?.startsWith("unexpected end of stream") == true
    }

    private companion object {
        val backoffMs = longArrayOf(5_000L, 15_000L, 45_000L)
        val retryableStatus = setOf(408, 429, 500, 502, 503, 504)
    }
}
