package dev.eav.core.crypto

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters

/**
 * RFC 9180 HPKE（Hybrid Public Key Encryption），Base 模式。
 *
 * 生产套件：DHKEM(X25519, HKDF-SHA256) + HKDF-SHA256 + AES-256-GCM
 * （kem_id=0x0020, kdf_id=0x0001, aead_id=0x0002）。
 *
 * 用途：服务端把每个文件的 content key（32 字节对称密钥）封装给客户端的
 * X25519 公钥，只有持有对应私钥的客户端能解开。
 *
 * 设计说明：
 * - X25519 使用 BouncyCastle 轻量级 API，JVM 与 Android 行为完全一致，
 *   不依赖各平台 JCA provider 对 "X25519" 算法名的支持差异；
 * - [openEnvelope] 的 decap 参数化：客户端私钥若存于 Android Keystore，
 *   可以把 DH 放进安全硬件完成，HKDF/AEAD 仍在软件里做。
 */
object Hpke {
    const val MODE_BASE: Int = 0x00
    const val KEM_ID_X25519_SHA256: Int = 0x0020
    const val KDF_ID_SHA256: Int = 0x0001
    const val AEAD_ID_AES_256_GCM: Int = 0x0002
    const val AEAD_ID_AES_128_GCM: Int = 0x0001

    private const val LABEL_PREFIX = "HPKE-v1"
    private const val GCM_TAG_BITS = 128

    /** HPKE 套件（当前仅 KEM/KDF 固定为 X25519+HKDF-SHA256，AEAD 可切换）。 */
    data class Suite(val aeadId: Int, val nk: Int) {
        val kemId: Int = KEM_ID_X25519_SHA256
        val kdfId: Int = KDF_ID_SHA256
        val suiteIdKem: ByteArray = "KEM".encodeToByteArray() + i2osp(kemId, 2)
        val suiteIdHpke: ByteArray =
            "HPKE".encodeToByteArray() + i2osp(kemId, 2) + i2osp(kdfId, 2) + i2osp(aeadId, 2)
    }

    val SUITE_AES_256 = Suite(AEAD_ID_AES_256_GCM, 32)
    val SUITE_AES_128 = Suite(AEAD_ID_AES_128_GCM, 16) // 仅用于对照 RFC 9180 附录测试向量

    // ------------------------------------------------------------------
    // HKDF (RFC 5869)
    // ------------------------------------------------------------------

    fun hmacSha256(key: ByteArray, vararg data: ByteArray): ByteArray {
        // RFC 5869: salt 为空时取 HashLen 个 0 字节
        val effectiveKey = if (key.isEmpty()) ByteArray(32) else key
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(effectiveKey, "HmacSHA256"))
        for (d in data) mac.update(d)
        return mac.doFinal()
    }

    fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray = hmacSha256(salt, ikm)

    fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length > 0 && length <= 255 * 32) { "invalid HKDF-Expand length $length" }
        var t = ByteArray(0)
        var out = ByteArray(0)
        var counter = 1
        while (out.size < length) {
            t = hmacSha256(prk, t, info, byteArrayOf(counter.toByte()))
            out += t
            counter++
        }
        return out.copyOf(length)
    }

    internal fun labeledExtract(suiteId: ByteArray, salt: ByteArray, label: String, ikm: ByteArray): ByteArray =
        hkdfExtract(salt, LABEL_PREFIX.encodeToByteArray() + suiteId + label.encodeToByteArray() + ikm)

    internal fun labeledExpand(suiteId: ByteArray, prk: ByteArray, label: String, info: ByteArray, length: Int): ByteArray =
        hkdfExpand(
            prk,
            i2osp(length, 2) + LABEL_PREFIX.encodeToByteArray() + suiteId + label.encodeToByteArray() + info,
            length,
        )

    // ------------------------------------------------------------------
    // DHKEM(X25519, HKDF-SHA256)
    // ------------------------------------------------------------------

    /** 生成 X25519 密钥对，返回 (skRaw, pkRaw)，各 32 字节。 */
    fun generateX25519KeyPair(): Pair<ByteArray, ByteArray> {
        val sk = X25519PrivateKeyParameters(SecureRandom())
        return sk.encoded to sk.generatePublicKey().encoded
    }

    /** 由私钥导出公钥（各 32 字节）。 */
    fun publicKeyFromPrivate(skRaw: ByteArray): ByteArray {
        require(skRaw.size == 32) { "X25519 private key must be 32 bytes" }
        return X25519PrivateKeyParameters(skRaw).generatePublicKey().encoded
    }

    /** RFC 9180 DeriveKeyPair —— 供确定性测试向量与可复现密钥生成使用。 */
    internal fun deriveKeyPair(suite: Suite, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val prk = labeledExtract(suite.suiteIdKem, ByteArray(0), "dkp_prk", ikm)
        val sk = labeledExpand(suite.suiteIdKem, prk, "sk", ByteArray(0), X25519PrivateKeyParameters.KEY_SIZE)
        val skParams = X25519PrivateKeyParameters(sk)
        return sk to skParams.generatePublicKey().encoded
    }

    private fun dh(sk: X25519PrivateKeyParameters, pkRaw: ByteArray): ByteArray {
        val agreement = X25519Agreement()
        agreement.init(sk)
        val out = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(pkRaw), out, 0)
        // RFC 7748: 全零共享密钥说明对端是低阶点，必须拒绝
        if (out.all { it == 0.toByte() }) error("X25519 shared secret is all-zero (low-order point)")
        return out
    }

    private fun extractAndExpand(suite: Suite, dh: ByteArray, kemContext: ByteArray): ByteArray {
        val eaePrk = labeledExtract(suite.suiteIdKem, ByteArray(0), "eae_prk", dh)
        return labeledExpand(suite.suiteIdKem, eaePrk, "shared_secret", kemContext, 32)
    }

    /** Encap：返回 (sharedSecret, enc)，enc = 临时公钥 32 字节。skEOverride 仅用于测试向量。 */
    internal fun dhkemEncap(suite: Suite, pkR: ByteArray, skEOverride: ByteArray? = null): Pair<ByteArray, ByteArray> {
        val skE = skEOverride?.let { X25519PrivateKeyParameters(it) } ?: X25519PrivateKeyParameters(SecureRandom())
        val pkE = skE.generatePublicKey().encoded
        val sharedSecret = extractAndExpand(suite, dh(skE, pkR), pkE + pkR)
        return sharedSecret to pkE
    }

    /** Decap：由 enc 恢复 sharedSecret。 */
    internal fun dhkemDecap(suite: Suite, skR: ByteArray, enc: ByteArray): ByteArray {
        val sk = X25519PrivateKeyParameters(skR)
        val pkR = sk.generatePublicKey().encoded
        return extractAndExpand(suite, dh(sk, enc), enc + pkR)
    }

    // ------------------------------------------------------------------
    // Key Schedule
    // ------------------------------------------------------------------

    internal class KeyScheduleResult(
        val key: ByteArray,
        val baseNonce: ByteArray,
        val keyScheduleContext: ByteArray,
        val secret: ByteArray,
    )

    internal fun keySchedule(suite: Suite, mode: Int, sharedSecret: ByteArray, info: ByteArray): KeyScheduleResult {
        val pskIdHash = labeledExtract(suite.suiteIdHpke, ByteArray(0), "psk_id_hash", ByteArray(0))
        val infoHash = labeledExtract(suite.suiteIdHpke, ByteArray(0), "info_hash", info)
        val keyScheduleContext = byteArrayOf(mode.toByte()) + pskIdHash + infoHash
        val secret = labeledExtract(suite.suiteIdHpke, sharedSecret, "secret", ByteArray(0))
        val key = labeledExpand(suite.suiteIdHpke, secret, "key", keyScheduleContext, suite.nk)
        val baseNonce = labeledExpand(suite.suiteIdHpke, secret, "base_nonce", keyScheduleContext, 12)
        return KeyScheduleResult(key, baseNonce, keyScheduleContext, secret)
    }

    // ------------------------------------------------------------------
    // AEAD
    // ------------------------------------------------------------------

    internal fun aeadSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    internal fun aeadOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext) // 篡改时抛 AEADBadTagException
    }

    internal fun computeNonce(baseNonce: ByteArray, seq: Long): ByteArray = xor(baseNonce, i2osp64(seq, 12))

    // ------------------------------------------------------------------
    // 对外高层接口
    // ------------------------------------------------------------------

    /**
     * 用接收者公钥封装 [plaintext]（HPKE Seal，Base 模式，seq=0 单次封装）。
     * 返回信封 = enc(32) || ciphertext。
     */
    fun sealToPublicKey(
        pkR: ByteArray,
        info: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
        suite: Suite = SUITE_AES_256,
    ): ByteArray {
        require(pkR.size == 32) { "X25519 public key must be 32 bytes" }
        val (sharedSecret, enc) = dhkemEncap(suite, pkR)
        val ks = keySchedule(suite, MODE_BASE, sharedSecret, info)
        val ct = aeadSeal(ks.key, computeNonce(ks.baseNonce, 0), aad, plaintext)
        return enc + ct
    }

    /**
     * 打开信封（HPKE Open，Base 模式）。
     *
     * @param decap 由 enc(32 字节) 恢复 32 字节 sharedSecret —— 私钥形态由调用方决定：
     *               软件私钥用 [decapSoftware]；Keystore 私钥则在安全硬件内完成 DH。
     */
    fun openEnvelope(
        env: ByteArray,
        info: ByteArray,
        aad: ByteArray,
        decap: (enc: ByteArray) -> ByteArray,
        suite: Suite = SUITE_AES_256,
    ): ByteArray {
        require(env.size >= 32 + 16) { "envelope too short: ${env.size} bytes" }
        val enc = env.copyOfRange(0, 32)
        val ct = env.copyOfRange(32, env.size)
        val sharedSecret = decap(enc)
        val ks = keySchedule(suite, MODE_BASE, sharedSecret, info)
        return aeadOpen(ks.key, computeNonce(ks.baseNonce, 0), aad, ct)
    }

    /** 软件私钥 Decap 便捷入口。 */
    fun decapSoftware(skRaw: ByteArray, enc: ByteArray, suite: Suite = SUITE_AES_256): ByteArray {
        require(skRaw.size == 32) { "X25519 private key must be 32 bytes" }
        return dhkemDecap(suite, skRaw, enc)
    }

    /**
     * 硬件/外部 DH Decap 入口（供 AndroidKeyStore TEE X25519 KeyAgreement 使用）：
     * 安全硬件只执行 X25519 DH 输出 32 字节 [dh]，此处校验非全零点并完成 RFC 9180 ExtractAndExpand。
     */
    fun decapFromDh(
        dh: ByteArray,
        enc: ByteArray,
        pkR: ByteArray,
        suite: Suite = SUITE_AES_256,
    ): ByteArray {
        require(dh.size == 32) { "X25519 DH output must be 32 bytes, got ${dh.size}" }
        require(enc.size == 32) { "enc must be 32 bytes, got ${enc.size}" }
        require(pkR.size == 32) { "pkR must be 32 bytes, got ${pkR.size}" }
        if (dh.all { it == 0.toByte() }) error("X25519 shared secret is all-zero (low-order point)")
        return extractAndExpand(suite, dh, enc + pkR)
    }
}
