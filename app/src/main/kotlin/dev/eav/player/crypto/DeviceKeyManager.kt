package dev.eav.player.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.eav.core.crypto.Hpke
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * 设备密钥管理（Android 端）。
 *
 * 当前实现（M2 起可用）：
 *   X25519 私钥由软件生成，用 Android Keystore 中的 AES-256-GCM 密钥做信封加密后落盘；
 *   私钥明文只在内存中短暂存在，应用数据目录被 root/备份导出也只会拿到密文。
 *
 * 计划（M4）：API 33+ 直接在 AndroidKeyStore 内生成 X25519 密钥对（TEE），
 * Hpke.openEnvelope 的 decap lambda 换成 KeyAgreement("X25519", "AndroidKeyStore")，
 * DH 在安全硬件内完成，连软件内存里都不再出现私钥。
 */
class DeviceKeyManager(context: Context) {

    private val appContext = context.applicationContext
    private val skFile = File(appContext.filesDir, "device_x25519.sk")

    @Volatile private var cachedSk: ByteArray? = null
    @Volatile private var cachedPk: ByteArray? = null

    /** 确保密钥对存在，返回 32 字节原始公钥。 */
    fun ensurePublicKey(): ByteArray {
        cachedPk?.let { return it }
        synchronized(this) {
            cachedPk?.let { return it }
            val sk = loadOrCreateSecretKey()
            val pk = Hpke.publicKeyFromPrivate(sk)
            cachedSk = sk
            cachedPk = pk
            return pk
        }
    }

    /**
     * 打开服务端下发的 HPKE 密钥信封，得到 content key（32 字节）。
     * @param info 必须与服务端一致：EavConstants.hpkeInfo(fileUuid)
     */
    fun openKeyEnvelope(envelope: ByteArray, info: ByteArray): ByteArray {
        val sk = cachedSk ?: loadOrCreateSecretKey()
        return Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
    }

    // ------------------------------------------------------------------

    private fun loadOrCreateSecretKey(): ByteArray {
        cachedSk?.let { return it }
        synchronized(this) {
            cachedSk?.let { return it }
            val sk = if (skFile.exists()) {
                val blob = skFile.readBytes()
                require(blob.size > 12) { "corrupt device key file" }
                val nonce = blob.copyOfRange(0, 12)
                val ct = blob.copyOfRange(12, blob.size)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, nonce))
                cipher.doFinal(ct)
            } else {
                val fresh = Hpke.generateX25519KeyPair().first
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                // AndroidKeyStore 默认开启 randomizedEncryptionRequired，加密必须由 Keystore 自动生成 IV
                cipher.init(Cipher.ENCRYPT_MODE, wrappingKey())
                val ct = cipher.doFinal(fresh)
                val nonce = cipher.iv
                require(nonce != null && nonce.size == 12) { "unexpected Keystore GCM IV length: ${nonce?.size}" }
                skFile.writeBytes(nonce + ct)
                fresh
            }
            cachedSk = sk
            return sk
        }
    }

    /** Keystore 里的 AES-256 包装密钥（密钥材料永不出安全硬件）。 */
    private fun wrappingKey(): javax.crypto.SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(WRAP_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        private const val WRAP_ALIAS = "eav_device_key_wrap"
    }
}
