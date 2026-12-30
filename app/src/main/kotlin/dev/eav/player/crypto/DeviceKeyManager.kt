package dev.eav.player.crypto

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.eav.core.crypto.Hpke
import dev.eav.core.toHex
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** 设备私钥存储模式（设置页可见，便于确认是否运行在 TEE 安全硬件中）。 */
enum class KeyStorageMode(val displayName: String) {
    HARDWARE_TEE_X25519("AndroidKeyStore TEE X25519（私钥不出硬件）"),
    SOFTWARE_KEYSTORE_WRAPPED("软件 X25519 + Keystore AES-256-GCM 信封"),
}

/**
 * 设备密钥管理（Android 端，M4 升级）：
 *
 * - **API 33+（优先）**：直接在 AndroidKeyStore（TEE）中生成 X25519 密钥对，`openKeyEnvelope` 的
 *   DH 运算通过 `KeyAgreement("X25519", "AndroidKeyStore")` 在安全硬件内完成，配合
 *   `Hpke.decapFromDh` 派生共享密钥，私钥全程永不进入应用进程内存。
 * - **兼容降级（API < 33 或 KeyMint < 2 不支持 CURVE_25519）**：自动回退到 M2/M3 方案
 *   （软件生成 X25519 + AndroidKeyStore AES-256-GCM 信封加密落盘）。
 * - **平滑升级**：若此前已落盘旧软件私钥 `device_x25519.sk`，升级到 TEE 后若遇到历史离线缓存的
 *   旧信封，自动只读回退旧密钥解封一次，避免旧离线缓存升级后不可用。
 */
class DeviceKeyManager(context: Context) {

    private val appContext = context.applicationContext
    private val skFile = File(appContext.filesDir, "device_x25519.sk")

    @Volatile private var cachedMode: KeyStorageMode? = null
    @Volatile private var cachedTeePk: ByteArray? = null
    @Volatile private var cachedSoftSk: ByteArray? = null
    @Volatile private var cachedSoftPk: ByteArray? = null

    /** 返回当前生效的密钥存储模式。 */
    fun storageMode(): KeyStorageMode {
        ensurePublicKey()
        return cachedMode ?: KeyStorageMode.SOFTWARE_KEYSTORE_WRAPPED
    }

    /** 返回公钥 SHA-256 短指纹（16 字符 hex，供 UI 展示核对）。 */
    fun publicKeyFingerprint(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(ensurePublicKey())
        return digest.copyOf(8).toHex()
    }

    /** 确保密钥对存在，返回 32 字节原始 X25519 公钥。 */
    fun ensurePublicKey(): ByteArray {
        cachedTeePk?.let { return it }
        if (cachedMode == KeyStorageMode.SOFTWARE_KEYSTORE_WRAPPED) {
            cachedSoftPk?.let { return it }
        }
        synchronized(this) {
            cachedTeePk?.let { return it }
            if (cachedMode == KeyStorageMode.SOFTWARE_KEYSTORE_WRAPPED) {
                cachedSoftPk?.let { return it }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val teePk = runCatching { loadOrCreateTeePublicKey() }.getOrNull()
                if (teePk != null) {
                    cachedTeePk = teePk
                    cachedMode = KeyStorageMode.HARDWARE_TEE_X25519
                    return teePk
                }
            }
            val sk = loadOrCreateSoftwareSecretKey()
            val pk = Hpke.publicKeyFromPrivate(sk)
            cachedSoftSk = sk
            cachedSoftPk = pk
            cachedMode = KeyStorageMode.SOFTWARE_KEYSTORE_WRAPPED
            return pk
        }
    }

    /**
     * 打开服务端下发或本地缓存的 HPKE 密钥信封，得到 content key（32 字节）。
     * @param info 必须与服务端一致：EavConstants.hpkeInfo(fileUuid)
     */
    fun openKeyEnvelope(envelope: ByteArray, info: ByteArray): ByteArray {
        val pkR = ensurePublicKey()
        if (cachedMode == KeyStorageMode.HARDWARE_TEE_X25519) {
            val teeResult = runCatching {
                Hpke.openEnvelope(
                    env = envelope,
                    info = info,
                    aad = info,
                    decap = { enc -> decapWithTee(enc, pkR) },
                )
            }
            if (teeResult.isSuccess) return teeResult.getOrThrow()

            // 若存在旧版软件私钥文件，尝试只读回退解封历史离线缓存信封
            if (skFile.exists()) {
                val legacySk = runCatching { loadExistingSoftwareSecretKey() }.getOrNull()
                if (legacySk != null) {
                    val legacyResult = runCatching {
                        Hpke.openEnvelope(
                            env = envelope,
                            info = info,
                            aad = info,
                            decap = { enc -> Hpke.decapSoftware(legacySk, enc) },
                        )
                    }
                    if (legacyResult.isSuccess) return legacyResult.getOrThrow()
                }
            }
            throw teeResult.exceptionOrNull()!!
        }

        val sk = cachedSoftSk ?: loadOrCreateSoftwareSecretKey()
        return Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
    }

    // ------------------------------------------------------------------
    // API 33+ AndroidKeyStore TEE X25519
    // ------------------------------------------------------------------

    private fun loadOrCreateTeePublicKey(): ByteArray {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existingCert = keyStore.getCertificate(TEE_ALIAS)
        if (existingCert != null && keyStore.containsAlias(TEE_ALIAS)) {
            return extractRawX25519PublicKey(existingCert.publicKey.encoded)
        }
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(TEE_ALIAS, KeyProperties.PURPOSE_AGREE_KEY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("x25519"))
            .build()
        kpg.initialize(spec)
        val pair = kpg.generateKeyPair()
        return extractRawX25519PublicKey(pair.public.encoded)
    }

    private fun decapWithTee(enc: ByteArray, pkR: ByteArray): ByteArray {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val privateKey = keyStore.getKey(TEE_ALIAS, null) as? PrivateKey
            ?: error("TEE X25519 private key missing")
        val ephemeralPub = buildX25519PublicKey(enc)
        val ka = runCatching { KeyAgreement.getInstance("XDH", ANDROID_KEYSTORE) }
            .recoverCatching { KeyAgreement.getInstance("X25519", ANDROID_KEYSTORE) }
            .getOrThrow()
        ka.init(privateKey)
        ka.doPhase(ephemeralPub, true)
        val dh = ka.generateSecret()
        return Hpke.decapFromDh(dh = dh, enc = enc, pkR = pkR)
    }

    private fun buildX25519PublicKey(raw32: ByteArray): PublicKey {
        require(raw32.size == 32) { "X25519 raw public key must be 32 bytes" }
        val spec = X509EncodedKeySpec(X25519_SPKI_PREFIX + raw32)
        val factory = runCatching { KeyFactory.getInstance("XDH") }
            .recoverCatching { KeyFactory.getInstance("X25519") }
            .getOrThrow()
        return factory.generatePublic(spec)
    }

    private fun extractRawX25519PublicKey(spkiDer: ByteArray): ByteArray {
        require(spkiDer.size == X25519_SPKI_PREFIX.size + 32) {
            "unexpected X25519 SPKI length: ${spkiDer.size}"
        }
        val prefix = spkiDer.copyOfRange(0, X25519_SPKI_PREFIX.size)
        require(prefix.contentEquals(X25519_SPKI_PREFIX)) {
            "unexpected X25519 SPKI prefix"
        }
        return spkiDer.copyOfRange(X25519_SPKI_PREFIX.size, spkiDer.size)
    }

    // ------------------------------------------------------------------
    // 软件 X25519 + Keystore AES-256-GCM 包装兜底
    // ------------------------------------------------------------------

    private fun loadExistingSoftwareSecretKey(): ByteArray {
        cachedSoftSk?.let { return it }
        synchronized(this) {
            cachedSoftSk?.let { return it }
            val blob = skFile.readBytes()
            require(blob.size > 12) { "corrupt device key file" }
            val nonce = blob.copyOfRange(0, 12)
            val ct = blob.copyOfRange(12, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, nonce))
            return cipher.doFinal(ct).also { cachedSoftSk = it }
        }
    }

    private fun loadOrCreateSoftwareSecretKey(): ByteArray {
        cachedSoftSk?.let { return it }
        synchronized(this) {
            cachedSoftSk?.let { return it }
            val sk = if (skFile.exists()) {
                loadExistingSoftwareSecretKey()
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
            cachedSoftSk = sk
            return sk
        }
    }

    /** Keystore 里的 AES-256 包装密钥（密钥材料永不出安全硬件）。 */
    private fun wrappingKey(): javax.crypto.SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getEntry(WRAP_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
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
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TEE_ALIAS = "eav_device_x25519_tee"
        private const val WRAP_ALIAS = "eav_device_key_wrap"

        /** RFC 8410 X25519 SubjectPublicKeyInfo DER 12 字节固定前缀（后接 32 字节原始公钥）。 */
        private val X25519_SPKI_PREFIX = byteArrayOf(
            0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00,
        )
    }
}
