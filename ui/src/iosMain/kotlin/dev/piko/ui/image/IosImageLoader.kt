package dev.piko.ui.image

import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.CacheStrategy
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.NetworkFetcher
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.request.Options
import dev.piko.shared.memory.PikoMemoryGovernor
import dev.piko.shared.memory.cacheBudget
import dev.piko.shared.network.cleanupStaleParallelTempDir
import dev.piko.ui.components.isCacheableHttpImageResponse
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.io.files.Path as KxPath
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL

private const val IOS_IMAGE_DISK_CACHE_BYTES = 160L * 1024L * 1024L
private const val IOS_IMAGE_BASE_MEMORY_BYTES = 64L * 1024L * 1024L

internal fun createIosLocalImageGuardInterceptor(
    maxBytes: Long = MAX_LOCAL_IMAGE_BYTES,
): LocalImageGuardInterceptor = LocalImageGuardInterceptor(
    maxBytes = maxBytes,
    platformLocalPath = { data ->
        if (data is NSURL && data.scheme?.lowercase() == "file") {
            data.path?.takeIf { it.isNotBlank() }?.toPath()
        } else {
            null
        }
    },
)

/**
 * iOS 上 Coil 既没有 OkHttp 也没有 JVM 的 ServiceLoader，取图的网络层必须显式接上：
 * 用宿主传入的辅助传输（`dev.piko.shared.network.createIosAuxiliaryHttpClient`）建 fetcher。
 * 磁盘缓存显式定向至应用私有 Caches 下的 `image_cache`（与 `IosCacheManagerFactory` 对齐），
 * 内存缓存遵循 [PikoMemoryGovernor.Shared] 水位策略并在低内存告警时自动收缩。
 *
 * 客户端由宿主持有；必须在创建第一个图片请求之前调用一次。
 */
@OptIn(ExperimentalCoilApi::class)
fun installIosImageLoader(
    httpClient: HttpClient,
    imageCacheDir: String? = null,
) {
    val parallelPartsDir = KxPath("${NSTemporaryDirectory().trimEnd('/')}/piko-img-parts")
    CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
        cleanupStaleParallelTempDir(parallelPartsDir)
    }
    SingletonImageLoader.setSafe { context ->
        val memoryCache = MemoryCache.Builder()
            .maxSizeBytes(PikoMemoryGovernor.Shared.policy.value.cacheBudget(IOS_IMAGE_BASE_MEMORY_BYTES))
            .build()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            PikoMemoryGovernor.Shared.policy.collect { policy ->
                val target = policy.cacheBudget(IOS_IMAGE_BASE_MEMORY_BYTES)
                memoryCache.maxSize = target
                memoryCache.trimToSize(target)
            }
        }
        ImageLoader.Builder(context)
            .memoryCache { memoryCache }
            .components {
                add(createIosLocalImageGuardInterceptor())
                add(
                    NetworkFetcher.Factory(
                        networkClient = { IosParallelImageNetworkClient(httpClient, parallelPartsDir) },
                        cacheStrategy = { IosSuccessOnlyCacheStrategy() },
                        concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() },
                    ),
                )
            }
            .apply {
                if (!imageCacheDir.isNullOrBlank()) {
                    diskCache {
                        DiskCache.Builder()
                            .directory(imageCacheDir.toPath())
                            .maxSizeBytes(IOS_IMAGE_DISK_CACHE_BYTES)
                            .build()
                    }
                }
            }
            .build()
    }
}

/**
 * 仅允许 HTTP 2xx 且非显式 0 字节的响应写入与复用磁盘缓存：
 * - 写盘时过滤 404/403/5xx 等失败状态码，避免云端临时异常造成永久负缓存；
 * - 读盘时遇到历史遗留的非 2xx 缓存条直接发起网络重拉并在 200 时覆写自愈。
 */
@OptIn(ExperimentalCoilApi::class)
private class IosSuccessOnlyCacheStrategy : CacheStrategy {
    override suspend fun read(
        cacheResponse: NetworkResponse,
        networkRequest: NetworkRequest,
        options: Options,
    ): CacheStrategy.ReadResult {
        val contentLength = cacheResponse.headers["Content-Length"]
        return if (isCacheableHttpImageResponse(cacheResponse.code, contentLength)) {
            CacheStrategy.ReadResult(cacheResponse)
        } else {
            CacheStrategy.ReadResult(networkRequest)
        }
    }

    override suspend fun write(
        cacheResponse: NetworkResponse?,
        networkRequest: NetworkRequest,
        networkResponse: NetworkResponse,
        options: Options,
    ): CacheStrategy.WriteResult {
        val cachedUsable = cacheResponse != null &&
            isCacheableHttpImageResponse(cacheResponse.code, cacheResponse.headers["Content-Length"])
        if (networkResponse.code == HTTP_NOT_MODIFIED && cachedUsable) {
            val combinedHeaders = mergeHeaders(cacheResponse.headers, networkResponse.headers)
            return CacheStrategy.WriteResult(
                cacheResponse.copy(
                    requestMillis = networkResponse.requestMillis,
                    responseMillis = networkResponse.responseMillis,
                    headers = combinedHeaders,
                    body = null,
                ),
            )
        }
        val contentLength = networkResponse.headers["Content-Length"]
        return if (isCacheableHttpImageResponse(networkResponse.code, contentLength)) {
            CacheStrategy.WriteResult(networkResponse)
        } else {
            CacheStrategy.WriteResult.DISABLED
        }
    }

    private fun mergeHeaders(base: NetworkHeaders, override: NetworkHeaders): NetworkHeaders =
        base.newBuilder().apply {
            for ((key, values) in override.asMap()) {
                set(key, values)
            }
        }.build()

    private companion object {
        const val HTTP_NOT_MODIFIED = 304
    }
}
