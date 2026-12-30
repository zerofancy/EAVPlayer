package dev.eav.player.player

import dev.eav.core.format.EavPreviewPack
import dev.eav.player.data.cache.ChunkCacheStore
import dev.eav.player.net.ApiClient

/**
 * 视频进度预览图包加载器（M4）：
 * - 优先读取本地缓存/保存目录中的 `<id>.preview.eavp` 密文；
 * - 未命中且在线时，一次请求 `GET /api/files/{id}/preview` 下载整包密文并落盘缓存；
 * - 内存中解密为 [EavPreviewPack]，供播放页拖动进度条与左右滑手势瞬间查帧（拖动全程零网络请求）。
 */
object PreviewPackLoader {

    suspend fun load(
        mediaId: String,
        contentKey: ByteArray,
        fileUuid: ByteArray,
        cacheStore: ChunkCacheStore,
        apiClient: ApiClient? = null,
        token: String? = null,
    ): EavPreviewPack? {
        // 1. 先尝试本地缓存/保存的密文预览包
        val cached = cacheStore.readPreviewCiphertext(mediaId)
        if (cached != null) {
            val decrypted = runCatching { EavPreviewPack.decrypt(contentKey, fileUuid, cached) }.getOrNull()
            if (decrypted != null) return decrypted
        }

        // 2. 在线一次拉取并落盘密文（离线场景直接返回 null）
        if (apiClient == null || token.isNullOrBlank()) return null
        val fetched = runCatching { apiClient.readPreviewPack(token, mediaId) }.getOrNull() ?: return null
        if (fetched.isEmpty()) return null
        val decrypted = runCatching { EavPreviewPack.decrypt(contentKey, fileUuid, fetched) }.getOrNull() ?: return null
        runCatching { cacheStore.writePreviewCiphertext(mediaId, fetched) }.getOrNull()
        return decrypted
    }
}
