package dev.eav.core.format

import dev.eav.core.EavConstants
import dev.eav.core.crypto.Hpke
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EavCoverAndPreviewTest {

    private val key = ByteArray(32) { (it * 7 + 3).toByte() }
    private val uuid = ByteArray(16) { (it + 0x10).toByte() }

    @Test
    fun blobWithEmbeddedCoverRoundtripAndBackwardCompatibility() {
        val payload = "hello-media-payload".encodeToByteArray()
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) + ByteArray(64) { it.toByte() }

        // 无封面：FLAG_HAS_COVER 不置位，cover 为 null
        val noCoverFile = EavBlob.encrypt(key, uuid, 42, EavConstants.FLAG_BLOB, payload)
        val noCoverHeader = EavReader.parseAndVerify(noCoverFile, key)
        assertFalse(noCoverHeader.hasCover)
        assertNull(noCoverHeader.cover)
        assertEquals(0, noCoverHeader.flags and EavConstants.FLAG_HAS_COVER)
        assertContentEquals(payload, EavReader.decryptAll(noCoverHeader, key, noCoverFile).single())

        // 有封面：内嵌在 header 之后、chunk 0 之前，MAC 保护 coverRecord
        val withCoverFile = EavBlob.encrypt(key, uuid, 42, EavConstants.FLAG_BLOB, payload, cover = CoverInput(fakePng))
        val header = EavReader.parseAndVerify(withCoverFile, key)
        assertTrue(header.hasCover)
        assertTrue(header.flags and EavConstants.FLAG_HAS_COVER != 0)
        val cover = assertNotNull(header.cover)
        assertEquals(CoverMime.PNG, cover.mime)
        assertEquals(header.headerSize.toLong(), cover.offset)
        assertEquals(fakePng.size + EavCover.OVERHEAD, cover.size)
        assertEquals(cover.offset + cover.size, header.chunks[0].offset)

        // 解密封面与主负载均逐字节一致
        val encCover = withCoverFile.copyOfRange(cover.offset.toInt(), cover.offset.toInt() + cover.size)
        assertContentEquals(fakePng, EavCover.decrypt(key, uuid, encCover))
        assertContentEquals(payload, EavReader.decryptAll(header, key, withCoverFile).single())

        // 篡改封面密文或换错 uuid 均触发 AEADBadTagException
        val tampered = encCover.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
        assertFailsWith<AEADBadTagException> { EavCover.decrypt(key, uuid, tampered) }
        val otherUuid = uuid.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() }
        assertFailsWith<AEADBadTagException> { EavCover.decrypt(key, otherUuid, encCover) }
    }

    @Test
    fun previewPackEncodeEncryptAndNearestLookup() {
        val frames = listOf(
            PreviewFrameInput(10_000_000L, byteArrayOf(10, 11, 12)),
            PreviewFrameInput(0L, byteArrayOf(0, 1, 2, 3)),
            PreviewFrameInput(5_000_000L, byteArrayOf(5, 6)),
        )
        val plain = EavPreviewPack.encode(160, 90, frames)
        val encrypted = EavPreviewPack.encrypt(key, uuid, plain)
        val pack = EavPreviewPack.decrypt(key, uuid, encrypted)

        assertEquals(160, pack.width)
        assertEquals(90, pack.height)
        assertEquals(3, pack.frames.size)
        assertEquals(listOf(0L, 5_000_000L, 10_000_000L), pack.frames.map { it.timeUs })

        assertContentEquals(byteArrayOf(0, 1, 2, 3), pack.findNearestFrameBytes(0L))
        assertContentEquals(byteArrayOf(0, 1, 2, 3), pack.findNearestFrameBytes(2_000_000L))
        assertContentEquals(byteArrayOf(5, 6), pack.findNearestFrameBytes(3_000_000L))
        assertContentEquals(byteArrayOf(5, 6), pack.findNearestFrameBytes(7_400_000L))
        assertContentEquals(byteArrayOf(10, 11, 12), pack.findNearestFrameBytes(8_000_000L))
        assertContentEquals(byteArrayOf(10, 11, 12), pack.findNearestFrameBytes(99_000_000L))

        val tampered = encrypted.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x55).toByte() }
        assertFailsWith<AEADBadTagException> { EavPreviewPack.decrypt(key, uuid, tampered) }
    }

    @Test
    fun hpkeDecapFromDhMatchesSoftwareDecap() {
        val (skR, pkR) = Hpke.generateX25519KeyPair()
        val info = EavConstants.hpkeInfo(uuid)
        val envelope = Hpke.sealToPublicKey(pkR, info, key, aad = info)

        val openedSoft = Hpke.openEnvelope(envelope, info, aad = info, decap = { enc -> Hpke.decapSoftware(skR, enc) })
        val openedExternalDh = Hpke.openEnvelope(envelope, info, aad = info, decap = { enc ->
            // 模拟 AndroidKeyStore TEE 只执行 X25519 DH 输出 32B dhSharedSecret
            val agreement = X25519Agreement()
            agreement.init(X25519PrivateKeyParameters(skR))
            val dh = ByteArray(32)
            agreement.calculateAgreement(X25519PublicKeyParameters(enc), dh, 0)
            Hpke.decapFromDh(dh = dh, enc = enc, pkR = pkR)
        })
        assertContentEquals(key, openedSoft)
        assertContentEquals(key, openedExternalDh)

        assertFailsWith<IllegalStateException> {
            Hpke.decapFromDh(ByteArray(32), envelope.copyOfRange(0, 32), pkR)
        }
    }
}
