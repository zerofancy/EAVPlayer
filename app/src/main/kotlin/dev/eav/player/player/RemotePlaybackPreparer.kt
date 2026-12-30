package dev.eav.player.player

import dev.eav.core.EavConstants
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import dev.eav.player.crypto.DeviceKeyManager
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient
import dev.eav.player.net.MediaItem
import java.io.File

/**
 * 统一播放准备结果：支持远程流式（[HttpChunkSource]）与本地离线回放（[FileChunkSource]）。
 */
class PreparedPlayback(
    val title: String,
    val mediaId: String,
    val contentKey: ByteArray,
    val header: EavHeader,
    val chunkSource: ChunkSource,
    val isOffline: Boolean,
    val isSaved: Boolean,
    val onRelease: () -> Unit = {},
)

/**
 * 播放起播准备器（M3 流式 + M4 离线直连 [FileChunkSource]）：
 * - [prepareOffline]：零网络请求！直接从 Room 记录的 `filesDir/eav-saved` 或 `cacheDir/eav-cache`
 *   读取头与 HPKE 信封，本地 TEE/Keystore 解封并验 MAC 后直连 [FileChunkSource]；
 * - [prepareRemote]：若本地已完整缓存/保存则优先直走 [FileChunkSource]（零流量秒开），
 *   否则走 [HttpChunkSource] 按 chunk 边界 Range 流式拉取。
 */
object RemotePlaybackPreparer {

    /** 纯离线起播（飞行模式可用，全程零网络）。 */
    suspend fun prepareOffline(
        mediaId: String,
        keyManager: DeviceKeyManager,
        cacheStore: ChunkCacheStore,
    ): PreparedPlayback {
        val meta = cacheStore.getMedia(mediaId)
            ?: error("本地未找到该媒体的缓存记录")
        if (!meta.isFullyCached) {
            error("该媒体尚未完整缓存（${meta.cachedChunks}/${meta.chunkCount} 块），无法离线播放")
        }
        val file = File(meta.cacheFilePath)
        if (!file.exists()) {
            error("本地密文文件已丢失：${file.name}")
        }
        val headerBytes = cacheStore.readHeaderIfCached(mediaId)
            ?: error("本地容器头未缓存或已失效")
        val envelope = cacheStore.getKeyEnvelope(mediaId)
            ?: error("本地缺少密钥信封，请联网后重新获取")

        val prefix = EavReader.parsePrefix(headerBytes)
        val info = EavConstants.hpkeInfo(prefix.fileUuid)
        val contentKey = keyManager.openKeyEnvelope(envelope, info)
        val verifiedHeader = EavReader.parseAndVerify(headerBytes, contentKey)

        cacheStore.markActive(mediaId)
        val fileSource = FileChunkSource(file)
        return PreparedPlayback(
            title = meta.title,
            mediaId = mediaId,
            contentKey = contentKey,
            header = verifiedHeader,
            chunkSource = fileSource,
            isOffline = true,
            isSaved = meta.isSaved,
            onRelease = { cacheStore.unmarkActive(mediaId) },
        )
    }

    /** 在线起播：若本地已完整缓存/保存则优先直走 [FileChunkSource]，损坏时自动降级回源。 */
    suspend fun prepare(
        apiClient: ApiClient,
        token: String,
        media: MediaItem,
        keyManager: DeviceKeyManager,
        cacheStore: ChunkCacheStore,
    ): PreparedPlayback {
        cacheStore.ensureMedia(
            mediaId = media.id,
            title = media.title,
            kind = media.kind,
            totalSize = media.size,
            durationMs = media.durationMs,
            hasCover = media.hasCover,
            hasPreview = media.hasPreview,
        )

        // 优先尝试本地完整缓存/保存直连 FileChunkSource（零网络、秒开）
        val localMeta = cacheStore.getMedia(media.id)
        if (localMeta != null && localMeta.isFullyCached) {
            val offlineAttempt = runCatching { prepareOffline(media.id, keyManager, cacheStore) }
            if (offlineAttempt.isSuccess) {
                return offlineAttempt.getOrThrow()
            }
        }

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

        suspend fun fetchEnvelopeWithAutoPubkey(forceRegisterPubkey: Boolean = false): ByteArray {
            if (forceRegisterPubkey) {
                apiClient.putPublicKey(token, keyManager.ensurePublicKey())
                return apiClient.readKeyEnvelope(token, media.id)
            }
            return try {
                apiClient.readKeyEnvelope(token, media.id)
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (msg.contains("no public key registered", ignoreCase = true) || msg.contains("401")) {
                    apiClient.putPublicKey(token, keyManager.ensurePublicKey())
                    apiClient.readKeyEnvelope(token, media.id)
                } else {
                    throw e
                }
            }
        }

        var envelopeFromCache = false
        var envelope = cacheStore.getKeyEnvelope(media.id)?.also { envelopeFromCache = true }
            ?: fetchEnvelopeWithAutoPubkey()

        val contentKey = runCatching {
            keyManager.openKeyEnvelope(envelope, info)
        }.recoverCatching {
            // 若缓存信封失效，或设备刚升级到 TEE 密钥但服务端仍存旧公钥，强制同步新公钥并重拉信封
            envelopeFromCache = false
            envelope = fetchEnvelopeWithAutoPubkey(forceRegisterPubkey = true)
            keyManager.openKeyEnvelope(envelope, info)
        }.getOrThrow()

        if (!envelopeFromCache) {
            cacheStore.saveKeyEnvelope(media.id, envelope)
        }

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

        cacheStore.markActive(media.id)
        val httpSource = HttpChunkSource.create(
            apiClient = apiClient,
            token = token,
            mediaId = media.id,
            title = media.title,
            kind = media.kind,
            totalSize = media.size,
            cacheStore = cacheStore,
            initialHeaderBytes = headerBytes,
        )
        return PreparedPlayback(
            title = media.title,
            mediaId = media.id,
            contentKey = contentKey,
            header = verifiedHeader,
            chunkSource = httpSource,
            isOffline = false,
            isSaved = cacheStore.getMedia(media.id)?.isSaved == true,
            onRelease = {
                httpSource.release()
                cacheStore.unmarkActive(media.id)
            },
        )
    }
}
