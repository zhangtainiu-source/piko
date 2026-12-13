package dev.piko.ui.image

import coil3.network.NetworkClient
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import coil3.network.ktor3.asNetworkClient
import dev.piko.shared.network.ParallelFetchedFile
import dev.piko.shared.network.ParallelRangeFileFetcher
import dev.piko.ui.components.IMAGE_EXPECTED_BYTES_KEY
import dev.piko.ui.components.IMAGE_PARALLEL_FETCH_THREADS_KEY
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.Buffer as KxBuffer
import kotlinx.io.files.Path as KxPath
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import kotlin.time.Clock

private const val STREAM_COPY_BUFFER_BYTES = 64 * 1024
private const val FALLBACK_LARGE_IMAGE_REQUEST_TIMEOUT_MS = 120_000L
private const val FALLBACK_LARGE_IMAGE_SOCKET_TIMEOUT_MS = 60_000L

/**
 * iOS 端 Coil 3 网络适配器：
 * - 普通缩略图与非 GET 请求直接走官方 [asNetworkClient] 单连接，零额外开销；
 * - 带有 [IMAGE_PARALLEL_FETCH_THREADS_KEY] >= 2 的看图器原图请求优先走 [ParallelRangeFileFetcher] 4 线程分片拉取，
 *   并在拼入 Coil 唯一 DiskCache 的过程中逐片立即删除临时分片，避免双份落盘与内存峰值；
 * - 遇到不支持 Range 或 429/503 降级时，静默回落单连接并局部放宽超时至 120s，不影响全局辅助 HTTP 客户端。
 */
internal class IosParallelImageNetworkClient(
    private val httpClient: HttpClient,
    tempDir: KxPath,
) : NetworkClient {
    private val delegate: NetworkClient = httpClient.asNetworkClient()
    private val parallelFetcher = ParallelRangeFileFetcher(
        httpClient = httpClient,
        tempDir = tempDir,
    )

    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T {
        val threads = request.extras[IMAGE_PARALLEL_FETCH_THREADS_KEY] ?: 0
        if (!request.method.equals("GET", ignoreCase = true) || threads < 2) {
            return delegate.executeRequest(request, block)
        }

        val expectedBytes = request.extras[IMAGE_EXPECTED_BYTES_KEY] ?: 0L
        val startedMs = Clock.System.now().toEpochMilliseconds()
        val fetched = parallelFetcher.fetchOrNull(
            url = request.url,
            headers = request.headers.asMap(),
            requestedThreads = threads,
            expectedBytes = expectedBytes,
        )
        if (fetched != null) {
            val completedMs = Clock.System.now().toEpochMilliseconds()
            val headers = NetworkHeaders.Builder().apply {
                fetched.contentType?.let { set(HttpHeaders.ContentType, it) }
                fetched.etag?.let { set(HttpHeaders.ETag, it) }
                fetched.lastModified?.let { set(HttpHeaders.LastModified, it) }
                set(HttpHeaders.ContentLength, fetched.totalBytes.toString())
            }.build()
            val response = NetworkResponse(
                code = 200,
                requestMillis = startedMs,
                responseMillis = completedMs,
                headers = headers,
                body = PartsNetworkResponseBody(fetched),
            )
            return try {
                block(response)
            } finally {
                fetched.close()
            }
        }

        return executeSingleStreamFallback(request, block)
    }

    private suspend fun <T> executeSingleStreamFallback(
        request: NetworkRequest,
        block: suspend (response: NetworkResponse) -> T,
    ): T = httpClient.prepareGet(request.url) {
        for ((key, values) in request.headers.asMap()) {
            for (value in values) {
                header(key, value)
            }
        }
        timeout {
            requestTimeoutMillis = FALLBACK_LARGE_IMAGE_REQUEST_TIMEOUT_MS
            socketTimeoutMillis = FALLBACK_LARGE_IMAGE_SOCKET_TIMEOUT_MS
        }
    }.execute { response ->
        val responseHeaders = NetworkHeaders.Builder().apply {
            for ((key, values) in response.headers.entries()) {
                set(key, values)
            }
        }.build()
        val channel = response.bodyAsChannel()
        val body = ChannelNetworkResponseBody(channel)
        try {
            block(
                NetworkResponse(
                    code = response.status.value,
                    requestMillis = response.requestTime.timestamp,
                    responseMillis = response.responseTime.timestamp,
                    headers = responseHeaders,
                    body = body,
                    delegate = response,
                ),
            )
        } finally {
            body.close()
        }
    }
}

private class PartsNetworkResponseBody(
    private val fetched: ParallelFetchedFile,
) : NetworkResponseBody {
    override suspend fun writeTo(sink: BufferedSink) = withContext(Dispatchers.IO) {
        val kxBuffer = KxBuffer()
        for (part in fetched.partFiles) {
            SystemFileSystem.source(part).use { rawSource ->
                while (true) {
                    val count = rawSource.readAtMostTo(kxBuffer, STREAM_COPY_BUFFER_BYTES.toLong())
                    if (count < 0L) break
                    if (count > 0L) sink.write(kxBuffer.readByteArray())
                }
            }
            // 每拼完一段立即删掉临时分片，减少写入期间瞬态磁盘占用
            runCatching { SystemFileSystem.delete(part, mustExist = false) }
        }
    }

    override suspend fun writeTo(fileSystem: FileSystem, path: Path) {
        fileSystem.write(path) {
            this@PartsNetworkResponseBody.writeTo(this)
        }
    }

    override fun close() {
        fetched.close()
    }
}

private class ChannelNetworkResponseBody(
    private val channel: ByteReadChannel,
) : NetworkResponseBody {
    override suspend fun writeTo(sink: BufferedSink) {
        val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
        while (true) {
            val count = channel.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > 0) sink.write(buffer, 0, count)
        }
    }

    override suspend fun writeTo(fileSystem: FileSystem, path: Path) {
        fileSystem.write(path) {
            this@ChannelNetworkResponseBody.writeTo(this)
        }
    }

    override fun close() {
        channel.cancel()
    }
}
