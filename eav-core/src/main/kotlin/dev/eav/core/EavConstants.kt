package dev.eav.core

/**
 * EAV 容器格式常量与顶层辅助函数。
 * 规格见 docs/EAV-SPEC-v0.md。
 */
object EavConstants {
    const val MAGIC_STR = "EAV1"
    val MAGIC: ByteArray = MAGIC_STR.encodeToByteArray()
    const val VERSION: Int = 0

    /** 轨道包含视频（解码器需要 codec csd） */
    const val FLAG_HAS_VIDEO = 1 shl 0
    /** 轨道包含音频 */
    const val FLAG_HAS_AUDIO = 1 shl 1
    /** chunk payload 是不透明整体（图片/整段音频原始字节），不做 sample 分帧 */
    const val FLAG_BLOB = 1 shl 2

    /** 明文头固定前缀长度 */
    const val PREFIX_SIZE = 48
    /** 单条 track 记录的固定部分长度（不含 csdLen + csd） */
    const val TRACK_RECORD_FIXED = 28
    /** 单条 chunk 表项长度：offset(8) + size(4) + startUs(8) */
    const val CHUNK_ENTRY_SIZE = 20
    /** 头部 HMAC-SHA256 长度 */
    const val MAC_SIZE = 32

    /** HPKE info 前缀：info = "EAV-v0" || fileUuid */
    val HPKE_INFO_PREFIX: ByteArray = "EAV-v0".encodeToByteArray()
    /** header MAC 密钥派生 info 前缀 */
    val HEADER_MAC_INFO_PREFIX: ByteArray = "eav-header-mac".encodeToByteArray()

    fun hpkeInfo(fileUuid: ByteArray): ByteArray = HPKE_INFO_PREFIX + fileUuid

    /**
     * 头部 MAC 密钥：Kh = HKDF-Expand(prk = contentKey, info = "eav-header-mac" || fileUuid, 32)。
     * contentKey 为 32 字节（= SHA-256 输出长度），满足 RFC 5869 对 prk 长度的要求。
     */
    fun headerMacKey(contentKey: ByteArray, fileUuid: ByteArray): ByteArray =
        dev.eav.core.crypto.Hpke.hkdfExpand(contentKey, HEADER_MAC_INFO_PREFIX + fileUuid, 32)
}
