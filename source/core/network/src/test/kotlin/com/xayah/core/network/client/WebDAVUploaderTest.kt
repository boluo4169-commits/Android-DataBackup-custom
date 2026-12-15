package com.xayah.core.network.client

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

class WebDAVUploaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val server = MockWebServer()
    private val waits = mutableListOf<Long>()
    private val logs = mutableListOf<String>()
    private val uploader = WebDAVUploader(OkHttpClient(), { logs.add(it) }, { waits.add(it) })
    private val bytes = ByteArray(4096) { it.toByte() }
    private lateinit var file: File

    @Before fun setUp() {
        server.start()
        file = temporary.newFile("user.tar.zst").apply { writeBytes(bytes) }
    }

    @After fun tearDown() = server.shutdown()

    private suspend fun put(
        path: String = file.name,
        size: () -> Long = { file.length() },
    ) {
        uploader.upload(file, server.url("/dav/$path").toString(), "test", size) { sent, total ->
            check(sent in 0..total)
        }
    }

    private fun ok() = MockResponse().setResponseCode(201)

    @Test(timeout = 20000) fun brokenWriteRestartsFileFromByteZeroOnNewConnection() = runBlocking {
        val large = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        file.writeBytes(large)
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_DURING_REQUEST_BODY))
        server.enqueue(ok())
        put()
        assertEquals(2, server.requestCount)
        val first = server.takeRequest()
        val retry = server.takeRequest()
        assertTrue(first.bodySize in 1L until large.size.toLong())
        assertEquals(0, retry.sequenceNumber)
        assertTrue(large.contentEquals(retry.body.readByteArray()))
        assertEquals(listOf(5_000L), waits)
    }

    @Test(timeout = 15000) fun onlyRetriesVerificationDuringCloudIndexLag() = runBlocking {
        server.enqueue(ok())
        var probes = 0
        put { if (++probes == 1) throw WebDAVUploader.HttpError(404) else file.length() }
        assertEquals(2, probes)
        assertEquals(1, server.requestCount)
    }

    @Test(timeout = 15000) fun noHiddenReplayOn503WithZeroRetryAfter() = runBlocking {
        repeat(4) { server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", 0)) }
        assertTrue(runCatching { put() }.exceptionOrNull() is IOException)
        assertEquals(4, server.requestCount)
        assertEquals(listOf(5_000L, 15_000L, 45_000L), waits)
    }

    @Test(timeout = 30000) fun disconnectOnVolume47DoesNotRestartEarlierVolumes() = runBlocking {
        val names = List(53) { i -> "user.tar.zst.part.a${'a' + i / 26}${'a' + i % 26}" }
        for ((i, name) in names.withIndex()) {
            if (i == 46) server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
            server.enqueue(ok())
            put(name)
        }
        val expected = names.toMutableList().apply { add(46, "user.tar.zst.part.abu") }
        assertEquals(54, server.requestCount)
        assertEquals(listOf(5_000L), waits)
        for (name in expected) {
            val request = server.takeRequest()
            assertEquals("PUT", request.method)
            assertEquals("/dav/$name", request.path)
            assertTrue(bytes.contentEquals(request.body.readByteArray()))
        }
    }

    @Test(timeout = 15000) fun exhaustsBudgetAfterFourRequests() = runBlocking {
        repeat(4) { server.enqueue(MockResponse().setResponseCode(500)) }
        val failure = runCatching { put() }.exceptionOrNull()
        assertTrue(failure is IOException && failure.message.orEmpty().contains("500"))
        assertEquals(listOf(5_000L, 15_000L, 45_000L), waits)
        assertEquals(4, server.requestCount)
    }

    @Test(timeout = 15000) fun doesNotRetryPermanentErrors() = runBlocking {
        for (code in listOf(400, 401, 403, 404, 413, 507)) {
            server.enqueue(MockResponse().setResponseCode(code))
            assertTrue(runCatching { put() }.exceptionOrNull() is IOException)
        }
        assertTrue(waits.isEmpty())
        assertEquals(6, server.requestCount)
    }

    @Test(timeout = 15000) fun respectsServerBackoff() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", 30))
        server.enqueue(ok())
        put()
        assertEquals(listOf(30_000L), waits)
    }

    @Test(timeout = 15000) fun verificationTimeoutDoesNotReplayPut() = runBlocking {
        server.enqueue(ok())
        var probes = 0
        put { if (++probes == 1) throw SocketTimeoutException() else file.length() }
        assertEquals(2, probes)
        assertEquals(1, server.requestCount)
        assertTrue(logs.any { "stage=verify" in it })
    }

    @Test(timeout = 15000) fun doesNotReportTruncatedFileAsSuccess() = runBlocking {
        repeat(4) { server.enqueue(ok()) }
        val failure = runCatching { put { file.length() - 1 } }.exceptionOrNull()
        assertTrue(failure is IOException && failure.message.orEmpty().contains("size mismatch"))
        assertEquals(4, server.requestCount)
    }

    @Test(timeout = 15000) fun cancellationStopsWaitingForServer() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val job = launch(start = CoroutineStart.UNDISPATCHED) { put() }
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue(job.isCancelled)
        assertTrue(waits.isEmpty())
        assertEquals(1, server.requestCount)
    }
}
