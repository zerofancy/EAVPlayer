package dev.eav.core.crypto

import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.Test

/**
 * 用 RFC 9180 Appendix A.1（DHKEM(X25519, HKDF-SHA256), HKDF-SHA256, AES-128-GCM）
 * 的官方测试向量逐层校验 HPKE 实现：
 * DeriveKeyPair → Encap → KeySchedule → Seal/Open。
 * 生产环境使用同 KEM/KDF 的 AES-256-GCM 套件，这里用 AES-128 是为了对上向量。
 */
class HpkeRfc9180Test {

    private val suite = Hpke.SUITE_AES_128

    private fun h(hex: String): ByteArray =
        hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun rfc9180AppendixA1BaseModeVector() {
        val info = h("4f6465206f6e2061204772656369616e2055726e")

        // ---- DeriveKeyPair(ikmE) ----
        val ikmE = h("7268600d403fce431561aef583ee1613527cff655c1343f29812e66706df3234")
        val (skEm, pkEm) = Hpke.deriveKeyPair(suite, ikmE)
        assertContentEquals(h("52c4a758a802cd8b936eceea314432798d5baf2d7e9235dc084ab1b9cfa2f736"), skEm)
        assertContentEquals(h("37fda3567bdbd628e88668c3c8d7e97d1d1253b6d4ea6d44c150f741f1bf4431"), pkEm)

        // ---- DeriveKeyPair(ikmR) ----
        val ikmR = h("6db9df30aa07dd42ee5e8181afdb977e538f5e1fec8a06223f33f7013e525037")
        val (skRm, pkRm) = Hpke.deriveKeyPair(suite, ikmR)
        assertContentEquals(h("4612c550263fc8ad58375df3f557aac531d26850903e55a9f23f21d8534e8ac8"), skRm)
        assertContentEquals(h("3948cfe0ad1ddb695d780e59077195da6c56506b027329794ab02bca80815c4d"), pkRm)

        // ---- Encap（用向量给定的临时私钥，确定性复现）----
        val (sharedSecret, enc) = Hpke.dhkemEncap(suite, pkRm, skEOverride = skEm)
        assertContentEquals(pkEm, enc)
        assertContentEquals(
            h("fe0e18c9f024ce43799ae393c7e8fe8fce9d218875e8227b0187c04e7d2ea1fc"),
            sharedSecret,
        )

        // ---- Decap 对称性 ----
        val decapShared = Hpke.dhkemDecap(suite, skRm, enc)
        assertContentEquals(sharedSecret, decapShared)

        // ---- KeySchedule (mode_base) ----
        val ks = Hpke.keySchedule(suite, Hpke.MODE_BASE, sharedSecret, info)
        assertContentEquals(
            h("00725611c9d98c07c03f60095cd32d400d8347d45ed67097bbad50fc56da742" +
                "d07cb6cffde367bb0565ba28bb02c90744a20f5ef37f30523526106f637abb05449"),
            ks.keyScheduleContext,
        )
        assertContentEquals(
            h("12fff91991e93b48de37e7daddb52981084bd8aa64289c3788471d9a9712f397"),
            ks.secret,
        )
        assertContentEquals(h("4531685d41d65f03dc48f6b8302c05b0"), ks.key)
        assertContentEquals(h("56d890e5accaaf011cff4b7d"), ks.baseNonce)

        // ---- Seal seq=0 ----
        val pt = h("4265617574792069732074727574682c20747275746820626561757479")
        val aad = h("436f756e742d30")
        val nonce = Hpke.computeNonce(ks.baseNonce, 0)
        assertContentEquals(h("56d890e5accaaf011cff4b7d"), nonce)
        val ct = Hpke.aeadSeal(ks.key, nonce, aad, pt)
        assertContentEquals(
            h("f938558b5d72f1a23810b4be2ab4f84331acc02fc97babc53a52ae8218a355a9" +
                "6d8770ac83d07bea87e13c512a"),
            ct,
        )

        // ---- Open round-trip ----
        assertContentEquals(pt, Hpke.aeadOpen(ks.key, nonce, aad, ct))

        // ---- seq=1 nonce 也应与向量一致（验证 XOR 计数器）----
        val nonce1 = Hpke.computeNonce(ks.baseNonce, 1)
        assertContentEquals(h("56d890e5accaaf011cff4b7c"), nonce1)
    }
}

/** 生产套件（AES-256-GCM）的高层接口往返与防篡改。 */
class HpkeRoundtripTest {

    private val info = "EAV-v0" .encodeToByteArray() + ByteArray(16) { it.toByte() }

    @Test
    fun sealOpenRoundtrip() {
        val (sk, pk) = Hpke.generateX25519KeyPair()
        val contentKey = ByteArray(32) { (it * 7 + 3).toByte() }
        val env = Hpke.sealToPublicKey(pk, info, contentKey, aad = info)
        val opened = Hpke.openEnvelope(env, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        assertContentEquals(contentKey, opened)
        // aad 不匹配 → 认证失败
        assertFailsWith<javax.crypto.AEADBadTagException> {
            Hpke.openEnvelope(env, info, aad = "other".encodeToByteArray(), decap = { enc -> Hpke.decapSoftware(sk, enc) })
        }
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val (sk, pk) = Hpke.generateX25519KeyPair()
        val env = Hpke.sealToPublicKey(pk, info, ByteArray(32) { 1 }, aad = info)
        val tampered = env.copyOf().also { it[40] = (it[40].toInt() xor 0x01).toByte() }
        assertFailsWith<javax.crypto.AEADBadTagException> {
            Hpke.openEnvelope(tampered, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        }
    }

    @Test
    fun tamperedEncapsulationIsRejected() {
        val (sk, pk) = Hpke.generateX25519KeyPair()
        val env = Hpke.sealToPublicKey(pk, info, ByteArray(32) { 1 }, aad = info)
        val tampered = env.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFailsWith<javax.crypto.AEADBadTagException> {
            Hpke.openEnvelope(tampered, info, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        }
    }

    @Test
    fun wrongInfoIsRejected() {
        val (sk, pk) = Hpke.generateX25519KeyPair()
        val env = Hpke.sealToPublicKey(pk, info, ByteArray(32) { 1 }, aad = info)
        val otherInfo = info.copyOf().also { it[5] = 0xFF.toByte() }
        assertFailsWith<javax.crypto.AEADBadTagException> {
            Hpke.openEnvelope(env, otherInfo, aad = info, decap = { enc -> Hpke.decapSoftware(sk, enc) })
        }
    }
}
