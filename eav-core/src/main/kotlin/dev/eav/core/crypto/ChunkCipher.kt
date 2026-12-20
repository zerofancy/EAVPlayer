package dev.eav.core.crypto

import dev.eav.core.EavConstants

/**
 * EAV 分块 AES-256-GCM 加解密。
 *
 * - nonce = chunkSalt(4B, 随机) || chunkIndex(8B, 大端) —— 同一 content key 下永不重复；
 *   GCM 一旦重复 nonce 会灾难性泄露明文与认证密钥，所以 salt 在入库时随机生成、随头持久化。
 * - aad = "EAV1" || fileUuid(16) || chunkIndex(4B) —— 把密文绑定到具体文件和具体位置，
 *   防止攻击者把 A 文件的 chunk 换到 B 文件、或把同一 chunk 重排/重放。
 */
class ChunkCipher(
    contentKey: ByteArray,
    private val fileUuid: ByteArray,
    chunkSalt: Int,
) {
    init {
        require(contentKey.size == 32) { "content key must be 32 bytes, got ${contentKey.size}" }
        require(fileUuid.size == 16) { "file uuid must be 16 bytes, got ${fileUuid.size}" }
    }

    private val contentKey: ByteArray = contentKey.copyOf()
    private val saltBytes: ByteArray = i2osp(chunkSalt, 4)

    fun seal(chunkIndex: Int, plaintext: ByteArray): ByteArray =
        Hpke.aeadSeal(contentKey, nonce(chunkIndex), aad(chunkIndex), plaintext)

    /** 认证失败（篡改/错位/换文件）时抛出 AEADBadTagException。 */
    fun open(chunkIndex: Int, ciphertext: ByteArray): ByteArray =
        Hpke.aeadOpen(contentKey, nonce(chunkIndex), aad(chunkIndex), ciphertext)

    fun nonce(chunkIndex: Int): ByteArray = saltBytes + i2osp64(chunkIndex.toLong(), 8)

    fun aad(chunkIndex: Int): ByteArray = EavConstants.MAGIC + fileUuid + i2osp(chunkIndex, 4)
}
