package dev.eav.player.player

import dev.eav.core.EavConstants
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import dev.eav.player.net.MediaItem

/**
 * 远程流式播放准备结果：已校验通过的头、已解封的 contentKey 与可复用的 [HttpChunkSource]。
 */
class PreparedRemotePlayback(
    val contentKey: ByteArray,
    val header: EavHeader,
    val chunkSource: HttpChunkSource,
)

/**
 * M3 远程流式起播准备器（与 `docs/EAV-SPEC-v0.md` §3.1 时序一致）：
 * 1. 在 SQLite + Room 登记媒体记录；
 * 2. 拉取或命中本地缓存的 `header`（提取 `fileUuid`）；
 * 3. 拉取或命中 Room 缓存的 HPKE 80B `envelope`，用设备私钥解封得到 `contentKey`（若缓存信封失效自动回源重拉）；
 * 4. 用 `contentKey` 校验 `header` MAC（若缓存头失效自动回源重拉并刷新缓存）；
 * 5. 构造可直接喂给 `EavDataSource` + `EavExtractor` 的 [HttpChunkSource]。
 */
object RemotePlaybackPreparer {

    suspend fun prepare(
        apiClient: ApiClient,
        token: String,
        media: MediaItem,
        keyManager: DeviceKeyManager,
        cacheStore: ChunkCacheStore,
    ): PreparedRemotePlayback {
        cacheStore.ensureMedia(media.id, media.title, media.kind, media.size)

        var headerFromCache = false
        var headerBytes = cacheStore.readHeaderIfCached(media.id)?.also { headerFromCache = true }
            ?: apiClient.readHeader(token, media.id)

        var prefix = runCatching { EavReader.parsePrefix(headerBytes) }.getOrElse {
            if (!headerFromCache) throw it
            cacheStore.invalidateHeader(media.id)
            headerFromCache = false
            headerBytes = apiClient.readHeader(token, media.id)
            EavReader.parsePrefix(headerBytes)
        }

        val info = EavConstants.hpkeInfo(prefix.fileUuid)

        // 优先使用 Room 中缓存的 HPKE 信封（仍为密文，依赖 Keystore 私钥解封），失败则回源重拉
        suspend fun fetchEnvelopeWithAutoPubkey(): ByteArray = try {
            apiClient.readKeyEnvelope(token, media.id)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            if (msg.contains("no public key registered", ignoreCase = true) || msg.contains("401")) {
                // 服务端尚未登记本设备公钥时自动注册后重试一次
                apiClient.putPublicKey(token, keyManager.ensurePublicKey())
                apiClient.readKeyEnvelope(token, media.id)
            } else {
                throw e
            }
        }

        var envelopeFromCache = false
        var envelope = cacheStore.getKeyEnvelope(media.id)?.also { envelopeFromCache = true }
            ?: fetchEnvelopeWithAutoPubkey()

        val contentKey = runCatching {
            keyManager.openKeyEnvelope(envelope, info)
        }.getOrElse { firstErr ->
            if (!envelopeFromCache) throw firstErr
            envelopeFromCache = false
            envelope = fetchEnvelopeWithAutoPubkey()
            keyManager.openKeyEnvelope(envelope, info)
        }
        if (!envelopeFromCache) {
            cacheStore.saveKeyEnvelope(media.id, envelope)
        }

        // 用 contentKey 校验头 MAC；若缓存头已损坏，回源重新拉取并覆盖缓存
        val verifiedHeader = runCatching {
            EavReader.parseAndVerify(headerBytes, contentKey)
        }.getOrElse { firstErr ->
            if (!headerFromCache) throw firstErr
            cacheStore.invalidateHeader(media.id)
            headerFromCache = false
            headerBytes = apiClient.readHeader(token, media.id)
            prefix = EavReader.parsePrefix(headerBytes)
            EavReader.parseAndVerify(headerBytes, contentKey)
        }
        if (!headerFromCache) {
            cacheStore.writeHeader(media.id, headerBytes, verifiedHeader.chunks.size)
        }

        val chunkSource = HttpChunkSource.create(
            apiClient = apiClient,
            token = token,
            mediaId = media.id,
            title = media.title,
            kind = media.kind,
            totalSize = media.size,
            cacheStore = cacheStore,
            initialHeaderBytes = headerBytes,
        )
        return PreparedRemotePlayback(
            contentKey = contentKey,
            header = verifiedHeader,
            chunkSource = chunkSource,
        )
    }
}
