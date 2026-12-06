package com.hans.aura.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** A stalled server must not hold the waveform worker. */
class WaveformDownloadTest {
    private val server = MockWebServer().apply { start() }
    private val file = File.createTempFile("waveform", ".tmp")
    private val url get() = server.url("/track").toString()

    @After
    fun tearDown() {
        file.delete()
        server.shutdown()
    }

    private fun client(readTimeoutMs: Long) =
        OkHttpClient.Builder().readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS).retryOnConnectionFailure(false).build()

    /** Sends the headers and one byte, then nothing, with the connection left open. */
    private fun stalling(block: suspend CoroutineScope.(url: String, stalled: CountDownLatch) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            val stalled = CountDownLatch(1)
            val sockets = mutableListOf<Socket>()
            thread(isDaemon = true) {
                runCatching {
                    val socket = listener.accept().also(sockets::add)
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 1000000\r\n\r\nx".toByteArray())
                        flush()
                    }
                    stalled.countDown()
                }
            }
            runBlocking { block("http://127.0.0.1:${listener.localPort}/track", stalled) }
            sockets.forEach { it.close() }
        }
    }

    @Test
    fun cancellingEndsAStalledDownloadAtOnce() = stalling { url, stalled ->
        val job = launch(Dispatchers.IO) { downloadStream(client(60_000), url, emptyMap(), file) }
        assertTrue(stalled.await(5, TimeUnit.SECONDS))
        withTimeout(5_000) { job.cancelAndJoin() }
    }

    @Test
    fun aStalledDownloadTimesOut() = stalling { url, _ ->
        val result = async(Dispatchers.IO) { runCatching { downloadStream(client(200), url, emptyMap(), file) } }
        assertTrue(withTimeout(5_000) { result.await() }.exceptionOrNull() is IOException)
    }

    @Test
    fun completeRefusedAndOversizedStreams() = runBlocking {
        val body = ByteArray(200_000) { it.toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(body)))
        assertTrue(downloadStream(client(5_000), url, mapOf("Authorization" to "token"), file))
        assertArrayEquals(body, file.readBytes())
        assertTrue(server.takeRequest().getHeader("Authorization") == "token")
        server.enqueue(MockResponse().setResponseCode(404))
        assertFalse(downloadStream(client(5_000), url, emptyMap(), file))
        server.enqueue(MockResponse().setBody(Buffer().write(body)))
        assertFalse(downloadStream(client(5_000), url, emptyMap(), file, maxBytes = 1_000))
    }
}
