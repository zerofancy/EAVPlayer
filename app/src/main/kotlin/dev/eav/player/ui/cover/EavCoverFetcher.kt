package dev.eav.player.ui.cover

import android.content.Context
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.CachePolicy
import coil3.request.Options
import dev.eav.core.EavConstants
import dev.eav.core.format.CoverMime
import dev.eav.core.format.EavCover
import dev.eav.core.hexToBytes
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import okio.Buffer
import okio.FileSystem

/** Coil 3 加密封面图请求模型。 */
data class EavCoverRequest(
    val mediaId: String,
    val serverUrl: String? = null,
    val token: String? = null,
)

/**
 * 内存 LRU contentKey 缓存，避免列表滑动加载多张封面时反复调用 Keystore/TEE 执行 HPKE DH。
 * 仅驻留内存，不落盘。
 */
class ContentKeyMemoryCache(private val capacity: Int = 64) {
    private val map = object : LinkedHashMap<String, ByteArray>(capacity + 2, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>?): Boolean =
            size > capacity
    }

    @Synchronized
    fun get(mediaId: String): ByteArray? = map[mediaId]

    @Synchronized
    fun put(mediaId: String, key: ByteArray) {
        map[mediaId] = key
    }

    @Synchronized
    fun clear() {
        map.clear()
    }
}

class EavCoverKeyer : Keyer<EavCoverRequest> {
    override fun key(data: EavCoverRequest, options: Options): String = "eav_cover:${data.mediaId}"
}

/**
 * Coil 3 自定义加密封面 Fetcher（M4）：
 * 1. 优先从本地 `.eav` 内嵌封面区或 `cacheDir/eav-cache/covers` 读取密文（飞行模式离线可用）；
 * 2. 未命中且在线时拉取 `GET /api/files/{id}/cover` 密文并落盘密文缓存；
 * 3. 使用 Room 缓存或在线拉取的 HPKE 信封 + `DeviceKeyManager`（TEE）解封 `contentKey`，
 *    在内存中解密封面字节交给 Coil 解码渲染；
 * 4. 配合 `diskCachePolicy(CachePolicy.DISABLED)`，确保磁盘永不出现明文封面图。
 */
class EavCoverFetcher(
    private val request: EavCoverRequest,
    private val cacheStore: ChunkCacheStore,
    private val keyManager: DeviceKeyManager,
    private val keyCache: ContentKeyMemoryCache,
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val mediaId = request.mediaId
        val uuid = runCatching { mediaId.hexToBytes() }.getOrNull()
            ?.takeIf { it.size == 16 } ?: return null

        var fromLocal = false
        var encryptedCover = cacheStore.readCoverCiphertext(mediaId)?.also { fromLocal = true }

        val serverUrl = request.serverUrl?.trim()?.takeIf { it.isNotEmpty() }
        val token = request.token?.takeIf { it.isNotBlank() }

        var apiClient: ApiClient? = null
        fun client(): ApiClient? {
            if (serverUrl == null || token == null) return null
            return apiClient ?: ApiClient(serverUrl).also { apiClient = it }
        }

        try {
            if (encryptedCover == null) {
                val fetched = client()?.readCover(token!!, mediaId) ?: return null
                if (fetched.isEmpty()) return null
                encryptedCover = fetched
                runCatching { cacheStore.writeCoverCache(mediaId, fetched) }.getOrNull()
            }

            val contentKey = resolveContentKey(mediaId, uuid, client(), token) ?: return null
            val plainBytes = runCatching { EavCover.decrypt(contentKey, uuid, encryptedCover) }.getOrNull()
                ?: return null
            val mime = CoverMime.detect(plainBytes).mimeType
            val buffer = Buffer().write(plainBytes)
            return SourceFetchResult(
                source = ImageSource(source = buffer, fileSystem = FileSystem.SYSTEM),
                mimeType = mime,
                dataSource = if (fromLocal) DataSource.DISK else DataSource.NETWORK,
            )
        } finally {
            apiClient?.close()
        }
    }

    private suspend fun resolveContentKey(
        mediaId: String,
        uuid: ByteArray,
        apiClient: ApiClient?,
        token: String?,
    ): ByteArray? {
        keyCache.get(mediaId)?.let { return it }
        val info = EavConstants.hpkeInfo(uuid)

        val cachedEnvelope = cacheStore.getKeyEnvelope(mediaId)
        if (cachedEnvelope != null) {
            val opened = runCatching { keyManager.openKeyEnvelope(cachedEnvelope, info) }.getOrNull()
            if (opened != null) {
                keyCache.put(mediaId, opened)
                return opened
            }
        }

        if (apiClient == null || token.isNullOrBlank()) return null
        val envelope = runCatching { apiClient.readKeyEnvelope(token, mediaId) }.recoverCatching {
            apiClient.putPublicKey(token, keyManager.ensurePublicKey())
            apiClient.readKeyEnvelope(token, mediaId)
        }.getOrNull() ?: return null

        val opened = runCatching { keyManager.openKeyEnvelope(envelope, info) }.recoverCatching {
            apiClient.putPublicKey(token, keyManager.ensurePublicKey())
            val retryEnv = apiClient.readKeyEnvelope(token, mediaId)
            keyManager.openKeyEnvelope(retryEnv, info).also {
                runCatching { cacheStore.saveKeyEnvelope(mediaId, retryEnv) }.getOrNull()
            }
        }.getOrNull() ?: return null

        // 若该媒体已在 Room 登记则顺手缓存信封（离线看封面与后续起播均可直接复用）
        runCatching { cacheStore.saveKeyEnvelope(mediaId, envelope) }.getOrNull()
        keyCache.put(mediaId, opened)
        return opened
    }

    class Factory(
        private val cacheStore: ChunkCacheStore,
        private val keyManager: DeviceKeyManager,
        private val keyCache: ContentKeyMemoryCache,
    ) : Fetcher.Factory<EavCoverRequest> {
        override fun create(
            data: EavCoverRequest,
            options: Options,
            imageLoader: ImageLoader,
        ): Fetcher = EavCoverFetcher(data, cacheStore, keyManager, keyCache)
    }
}

/** 创建专用于 EAV 加密封面的 Coil 3 ImageLoader（禁用明文磁盘缓存）。 */
fun createEavImageLoader(
    context: Context,
    cacheStore: ChunkCacheStore,
    keyManager: DeviceKeyManager,
    keyCache: ContentKeyMemoryCache,
): ImageLoader = ImageLoader.Builder(context.applicationContext)
    .diskCachePolicy(CachePolicy.DISABLED)
    .components {
        add(EavCoverKeyer())
        add(EavCoverFetcher.Factory(cacheStore, keyManager, keyCache))
    }
    .build()
