package dev.piko.shared.network

import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.uuid.Uuid

private val CONTENT_RANGE_TOTAL_REGEX = Regex(
    """^bytes\s+[0-9]+-[0-9]+/([0-9]+)$""",
    RegexOption.IGNORE_CASE,
)

private const val COPY_BUFFER_BYTES = 64 * 1024
private const val PROBE_TIMEOUT_MS = 20_000L
private const val PART_REQUEST_TIMEOUT_MS = 120_000L
private const val PART_SOCKET_TIMEOUT_MS = 60_000L

/**
 * 并发分片下载完成后的瞬态分片集合。
 * 调用方在把各分段顺序写进最终目标（例如 Coil DiskCache）后，必须调用 [close] 彻底删除临时目录。
 */
class ParallelFetchedFile(
    val totalBytes: Long,
    val contentType: String?,
    val etag: String?,
    val lastModified: String?,
    val partFiles: List<Path>,
    val workDir: Path,
) : AutoCloseable {
    override fun close() {
        deleteDirectoryQuietly(workDir)
    }
}

/**
 * 面向看图器大图（如 20～30 MB 原图）的轻量多线程 HTTP Range 分片拉取器：
 * - 先发 `GET Range: bytes=0-0` 探针确认服务端支持 `206 Partial Content` 与文件总字节数（避免 `HEAD` 在部分签名直链上触发 403）；
 * - 仅对 `>= [minParallelBytes]` 的大图拆分为 2～4 段并发流式落盘（64 KiB 缓冲，内存峰值 < 300 KiB）；
 * - 通过全局信号量 [maxGlobalConnections] 与预热信号量 [maxPrefetchConnections] 严控并发连接数，避免快速滑图触发 CDN 限流；
 * - 遇到不支持 Range、429/503 或任意分片异常时自动清理临时文件并返回 `null`，交由上层静默退回普通单连接拉取。
 */
class ParallelRangeFileFetcher(
    private val httpClient: HttpClient,
    private val tempDir: Path,
    maxGlobalConnections: Int = 6,
    maxPrefetchConnections: Int = 2,
    private val minParallelBytes: Long = DEFAULT_MIN_PARALLEL_BYTES,
) {
    private val globalSemaphore = Semaphore(maxGlobalConnections.coerceAtLeast(1))
    private val prefetchSemaphore = Semaphore(maxPrefetchConnections.coerceAtLeast(1))

    suspend fun fetchOrNull(
        url: String,
        headers: Map<String, List<String>> = emptyMap(),
        requestedThreads: Int,
        expectedBytes: Long = 0L,
    ): ParallelFetchedFile? {
        val partCount = requestedThreads.coerceAtMost(MAX_PARTS)
        if (partCount < 2) return null
        if (expectedBytes > 0L && expectedBytes < minParallelBytes) return null

        val isPrefetch = partCount <= PREFETCH_MAX_PARTS
        return if (isPrefetch) {
            prefetchSemaphore.withPermit {
                fetchInternal(url, headers, partCount)
            }
        } else {
            fetchInternal(url, headers, partCount)
        }
    }

    private suspend fun fetchInternal(
        url: String,
        headers: Map<String, List<String>>,
        partCount: Int,
    ): ParallelFetchedFile? {
        val probe = probeRangeSupport(url, headers) ?: return null
        if (probe.totalBytes < minParallelBytes) return null

        val ranges = splitByteRanges(probe.totalBytes, partCount)
        if (ranges.size < 2) return null

        val workDir = Path(tempDir, Uuid.random().toString())
        val partPaths = ranges.indices.map { idx -> Path(workDir, "part_$idx.tmp") }

        try {
            withContext(Dispatchers.IO) {
                SystemFileSystem.createDirectories(workDir)
            }
            coroutineScope {
                ranges.mapIndexed { idx, range ->
                    async(Dispatchers.IO) {
                        downloadPart(
                            url = url,
                            headers = headers,
                            start = range.first,
                            endInclusive = range.last,
                            destination = partPaths[idx],
                        )
                    }
                }.awaitAll()
            }
            return ParallelFetchedFile(
                totalBytes = probe.totalBytes,
                contentType = probe.contentType,
                etag = probe.etag,
                lastModified = probe.lastModified,
                partFiles = partPaths,
                workDir = workDir,
            )
        } catch (e: CancellationException) {
            deleteDirectoryQuietly(workDir)
            throw e
        } catch (_: Throwable) {
            deleteDirectoryQuietly(workDir)
            return null
        }
    }

    private data class ProbeResult(
        val totalBytes: Long,
        val contentType: String?,
        val etag: String?,
        val lastModified: String?,
    )

    private suspend fun probeRangeSupport(
        url: String,
        headers: Map<String, List<String>>,
    ): ProbeResult? = try {
        globalSemaphore.withPermit {
            httpClient.prepareGet(url) {
                applyForwardedHeaders(headers)
                header(HttpHeaders.Range, "bytes=0-0")
                timeout {
                    requestTimeoutMillis = PROBE_TIMEOUT_MS
                    socketTimeoutMillis = PROBE_TIMEOUT_MS
                }
            }.execute { response ->
                if (response.status != HttpStatusCode.PartialContent) return@execute null
                val contentRange = response.headers[HttpHeaders.ContentRange]?.trim() ?: return@execute null
                val totalBytes = parseTotalBytesFromContentRange(contentRange) ?: return@execute null
                ProbeResult(
                    totalBytes = totalBytes,
                    contentType = response.headers[HttpHeaders.ContentType],
                    etag = response.headers[HttpHeaders.ETag],
                    lastModified = response.headers[HttpHeaders.LastModified],
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun downloadPart(
        url: String,
        headers: Map<String, List<String>>,
        start: Long,
        endInclusive: Long,
        destination: Path,
    ) {
        val expectedLength = endInclusive - start + 1L
        globalSemaphore.withPermit {
            httpClient.prepareGet(url) {
                applyForwardedHeaders(headers)
                header(HttpHeaders.Range, "bytes=$start-$endInclusive")
                timeout {
                    requestTimeoutMillis = PART_REQUEST_TIMEOUT_MS
                    socketTimeoutMillis = PART_SOCKET_TIMEOUT_MS
                }
            }.execute { response ->
                if (response.status != HttpStatusCode.PartialContent) {
                    error("Unexpected range status: ${response.status.value}")
                }
                val channel = response.bodyAsChannel()
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var written = 0L
                SystemFileSystem.sink(destination).buffered().use { sink ->
                    while (true) {
                        val count = channel.readAvailable(buffer, 0, buffer.size)
                        if (count < 0) break
                        if (count == 0) continue
                        sink.write(buffer, 0, count)
                        written += count
                        if (written > expectedLength) {
                            error("Range part exceeded expected bytes: written=$written, expected=$expectedLength")
                        }
                    }
                    sink.flush()
                }
                if (written != expectedLength) {
                    error("Range part truncated: written=$written, expected=$expectedLength")
                }
            }
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.applyForwardedHeaders(
        headers: Map<String, List<String>>,
    ) {
        for ((key, values) in headers) {
            if (key.equals(HttpHeaders.Range, ignoreCase = true) ||
                key.equals(HttpHeaders.IfRange, ignoreCase = true) ||
                key.equals(HttpHeaders.CacheControl, ignoreCase = true)
            ) {
                continue
            }
            for (value in values) {
                header(key, value)
            }
        }
    }

    companion object {
        const val DEFAULT_MIN_PARALLEL_BYTES: Long = 2L * 1024L * 1024L
        private const val MAX_PARTS: Int = 4
        private const val PREFETCH_MAX_PARTS: Int = 2

        internal fun parseTotalBytesFromContentRange(header: String): Long? {
            val match = CONTENT_RANGE_TOTAL_REGEX.matchEntire(header.trim()) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it > 0L }
        }

        internal fun splitByteRanges(totalBytes: Long, partCount: Int): List<LongRange> {
            if (totalBytes <= 0L || partCount <= 1) return emptyList()
            val actualParts = partCount.toLong().coerceAtMost(totalBytes).toInt()
            val baseSize = totalBytes / actualParts
            val remainder = totalBytes % actualParts
            var offset = 0L
            return buildList(actualParts) {
                for (index in 0 until actualParts) {
                    val length = baseSize + if (index < remainder) 1L else 0L
                    val end = offset + length - 1L
                    add(offset..end)
                    offset = end + 1L
                }
            }
        }
    }
}

/** 清理上次异常强杀可能遗留在临时分片目录中的 `.tmp` 残片。 */
fun cleanupStaleParallelTempDir(tempDir: Path) {
    deleteDirectoryQuietly(tempDir)
}

private fun deleteDirectoryQuietly(dir: Path) {
    runCatching {
        val meta = SystemFileSystem.metadataOrNull(dir) ?: return
        if (meta.isDirectory) {
            for (child in SystemFileSystem.list(dir)) {
                deleteDirectoryQuietly(child)
            }
        }
        SystemFileSystem.delete(dir, mustExist = false)
    }
}
