package dev.piko.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import java.nio.file.Files
import java.util.Comparator
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParallelRangeFileFetcherTest {
    private lateinit var tempDir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("piko-parallel-fetch-")
    }

    @AfterTest
    fun tearDown() {
        Files.walk(tempDir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test
    fun `splits large image into 4 parallel range parts and merges byte-for-byte`() = runBlocking {
        val payload = ByteArray(1024 * 32 + 17) { index -> ((index * 31 + 7) and 0xFF).toByte() }
        val rangeCalls = AtomicInteger(0)
        val engine = MockEngine { request ->
            val range = request.headers[HttpHeaders.Range]
            if (range != null && range.startsWith("bytes=")) {
                val bounds = range.removePrefix("bytes=").split('-')
                val start = bounds[0].toInt()
                val end = bounds[1].toInt()
                rangeCalls.incrementAndGet()
                respond(
                    content = payload.copyOfRange(start, end + 1),
                    status = HttpStatusCode.PartialContent,
                    headers = Headers.build {
                        append(HttpHeaders.ContentType, "image/jpeg")
                        append(HttpHeaders.ContentRange, "bytes $start-$end/${payload.size}")
                        append(HttpHeaders.ETag, "\"etag-1\"")
                    },
                )
            } else {
                respond(payload, HttpStatusCode.OK)
            }
        }
        val client = HttpClient(engine) { install(HttpTimeout) }
        val fetcher = ParallelRangeFileFetcher(
            httpClient = client,
            tempDir = Path(tempDir.toString()),
            minParallelBytes = 1024L,
        )
        try {
            val fetched = fetcher.fetchOrNull(
                url = "https://cdn.example.invalid/photo.jpg?sig=abc",
                requestedThreads = 4,
                expectedBytes = payload.size.toLong(),
            )
            assertNotNull(fetched)
            assertEquals(payload.size.toLong(), fetched.totalBytes)
            assertEquals("image/jpeg", fetched.contentType)
            assertEquals("\"etag-1\"", fetched.etag)
            assertEquals(4, fetched.partFiles.size)
            // 1 次 0-0 探针 + 4 次并发分片
            assertEquals(5, rangeCalls.get())

            val merged = ByteArray(payload.size)
            var cursor = 0
            for (part in fetched.partFiles) {
                val bytes = SystemFileSystem.source(part).buffered().use { it.readByteArray() }
                bytes.copyInto(merged, cursor)
                cursor += bytes.size
            }
            assertContentEquals(payload, merged)

            val workDirPath = fetched.workDir
            fetched.close()
            assertFalse(SystemFileSystem.exists(workDirPath), "close 后必须彻底清理临时分片目录")
        } finally {
            client.close()
        }
    }

    @Test
    fun `falls back gracefully on 200 non-range or 429 rate limit and skips small files`() = runBlocking {
        val requests = AtomicInteger(0)
        val engine = MockEngine { request ->
            requests.incrementAndGet()
            when {
                request.url.toString().contains("no-range") -> respond(
                    content = ByteArray(4096),
                    status = HttpStatusCode.OK,
                )
                request.headers[HttpHeaders.Range] == "bytes=0-0" -> respond(
                    content = byteArrayOf(1),
                    status = HttpStatusCode.PartialContent,
                    headers = Headers.build {
                        append(HttpHeaders.ContentRange, "bytes 0-0/8192")
                    },
                )
                else -> respond(
                    content = "rate limited",
                    status = HttpStatusCode.TooManyRequests,
                )
            }
        }
        val client = HttpClient(engine) { install(HttpTimeout) }
        val fetcher = ParallelRangeFileFetcher(
            httpClient = client,
            tempDir = Path(tempDir.toString()),
            minParallelBytes = 4096L,
        )
        try {
            // 小于门槛的文件直接跳过，不发探针请求
            assertNull(fetcher.fetchOrNull("https://cdn.example.invalid/small.jpg", requestedThreads = 4, expectedBytes = 1024L))
            assertEquals(0, requests.get())

            // 服务端不支持 Range（回 200）时返回 null 交由上层退回单连接
            assertNull(fetcher.fetchOrNull("https://cdn.example.invalid/no-range.jpg", requestedThreads = 4, expectedBytes = 8192L))

            // 分片遇到 429 限流时自动降级返回 null，且不遗留临时目录
            assertNull(fetcher.fetchOrNull("https://cdn.example.invalid/rate-limited.jpg", requestedThreads = 4, expectedBytes = 8192L))
            assertTrue(Files.list(tempDir).use { it.count() == 0L }, "降级后不得遗留临时分片目录")
        } finally {
            client.close()
        }
    }

    @Test
    fun `cancellation cleans up partial temporary files immediately`() = runBlocking {
        val engine = MockEngine { request ->
            if (request.headers[HttpHeaders.Range] == "bytes=0-0") {
                respond(
                    content = byteArrayOf(1),
                    status = HttpStatusCode.PartialContent,
                    headers = Headers.build {
                        append(HttpHeaders.ContentRange, "bytes 0-0/8192")
                    },
                )
            } else {
                delay(5_000L)
                respond(ByteArray(2048), HttpStatusCode.PartialContent)
            }
        }
        val client = HttpClient(engine) { install(HttpTimeout) }
        val fetcher = ParallelRangeFileFetcher(
            httpClient = client,
            tempDir = Path(tempDir.toString()),
            minParallelBytes = 1024L,
        )
        try {
            val job = async {
                fetcher.fetchOrNull("https://cdn.example.invalid/slow.jpg", requestedThreads = 4, expectedBytes = 8192L)
            }
            delay(80L)
            job.cancel()
            assertFailsWith<CancellationException> { job.await() }
            assertTrue(Files.list(tempDir).use { it.count() == 0L }, "取消下载后不得遗留临时分片目录")
        } finally {
            client.close()
        }
    }
}
