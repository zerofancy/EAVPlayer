package dev.eav.core.crypto

import dev.eav.core.EavConstants
import dev.eav.core.format.EavBlob
import dev.eav.core.format.EavFormatException
import dev.eav.core.format.EavReader
import dev.eav.core.format.EavWriter
import dev.eav.core.format.ChunkEntry
import dev.eav.core.format.EavHeader
import dev.eav.core.format.SampleFraming
import dev.eav.core.format.TrackMeta
import dev.eav.core.format.Codec
import java.security.SecureRandom
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals

class ChunkCipherTest {

    private val random = SecureRandom()
    private val key = ByteArray(32).also { random.nextBytes(it) }
    private val uuid = ByteArray(16).also { random.nextBytes(it) }
    private val salt = random.nextInt()

    @Test
    fun roundtripAcrossIndexes() {
        val cipher = ChunkCipher(key, uuid, salt)
        for (index in listOf(0, 1, 42, 1000)) {
            val pt = "hello chunk $index".encodeToByteArray()
            val ct = cipher.seal(index, pt)
            assertContentEquals(pt, cipher.open(index, ct))
        }
    }

    @Test
    fun samePlaintextDifferentIndexProducesDifferentCiphertext() {
        // nonce 必须随 chunk index 变化，否则 GCM nonce 重用
        val cipher = ChunkCipher(key, uuid, salt)
        val pt = ByteArray(64) { 0x5A }
        val ct0 = cipher.seal(0, pt)
        val ct1 = cipher.seal(1, pt)
        check(!ct0.contentEquals(ct1)) { "nonce reuse: identical ciphertext at index 0 and 1" }
    }

    @Test
    fun wrongIndexFails() {
        val cipher = ChunkCipher(key, uuid, salt)
        val ct = cipher.seal(3, "secret".encodeToByteArray())
        assertFailsWith<javax.crypto.AEADBadTagException> { cipher.open(4, ct) }
    }

    @Test
    fun wrongUuidFails() {
        val ct = ChunkCipher(key, uuid, salt).seal(0, "secret".encodeToByteArray())
        val otherUuid = uuid.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFailsWith<javax.crypto.AEADBadTagException> { ChunkCipher(key, otherUuid, salt).open(0, ct) }
    }

    @Test
    fun tamperedCiphertextFails() {
        val cipher = ChunkCipher(key, uuid, salt)
        val ct = cipher.seal(0, "secret".encodeToByteArray())
        ct[ct.size - 1] = (ct[ct.size - 1].toInt() xor 0x01).toByte()
        assertFailsWith<javax.crypto.AEADBadTagException> { cipher.open(0, ct) }
    }
}

class EavFormatTest {

    private val random = SecureRandom()
    private val key = ByteArray(32).also { random.nextBytes(it) }
    private val uuid = ByteArray(16).also { random.nextBytes(it) }

    private fun sampleHeader(chunkCount: Int = 3): EavHeader {
        val tracks = listOf(
            TrackMeta(
                trackId = 0, codec = Codec.H264, timescale = 90000, durationTs = 900000,
                width = 1920, height = 1080, csd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e),
            ),
            TrackMeta(
                trackId = 1, codec = Codec.AAC, timescale = 48000, durationTs = 480000,
                sampleRate = 48000, channels = 2, csd = byteArrayOf(0x11, 0x90.toByte()),
            ),
        )
        val chunks = (0 until chunkCount).map { i ->
            ChunkEntry(offset = 1000L + i * 500, size = 480, startUs = i * 2_000_000L)
        }
        return EavHeader(
            flags = EavConstants.FLAG_HAS_VIDEO or EavConstants.FLAG_HAS_AUDIO,
            fileUuid = uuid,
            chunkSalt = 0x12345678,
            totalDurationUs = 6_000_000,
            tracks = tracks,
            chunks = chunks,
        )
    }

    @Test
    fun headerBuildParseRoundtrip() {
        val header = sampleHeader()
        val bytes = EavWriter.buildHeader(header, key)
        assertEquals(bytes.size, EavReader.parsePrefix(bytes).headerSize)

        val parsed = EavReader.parseAndVerify(bytes, key)
        assertEquals(header.flags, parsed.flags)
        assertContentEquals(uuid, parsed.fileUuid)
        assertEquals(header.chunkSalt, parsed.chunkSalt)
        assertEquals(header.totalDurationUs, parsed.totalDurationUs)
        assertEquals(2, parsed.tracks.size)
        assertEquals(Codec.H264, parsed.tracks[0].codec)
        assertEquals(1920, parsed.tracks[0].width)
        assertContentEquals(header.tracks[0].csd, parsed.tracks[0].csd)
        assertEquals(Codec.AAC, parsed.tracks[1].codec)
        assertEquals(48000, parsed.tracks[1].sampleRate)
        assertEquals(3, parsed.chunks.size)
        assertEquals(1500L, parsed.chunks[1].offset)
        assertEquals(480, parsed.chunks[1].size)
        assertEquals(2_000_000L, parsed.chunks[1].startUs)
    }

    @Test
    fun macDetectsTamperedHeader() {
        val bytes = EavWriter.buildHeader(sampleHeader(), key)
        bytes[30] = (bytes[30].toInt() xor 0x01).toByte() // 改 chunkSalt
        assertFailsWith<EavFormatException> { EavReader.parseAndVerify(bytes, key) }
    }

    @Test
    fun macDetectsWrongKey() {
        val bytes = EavWriter.buildHeader(sampleHeader(), key)
        val wrongKey = ByteArray(32) { 9 }
        assertFailsWith<EavFormatException> { EavReader.parseAndVerify(bytes, wrongKey) }
    }

    @Test
    fun blobEncryptDecryptRoundtrip() {
        val payload = ByteArray(4096) { random.nextInt(256).toByte() }
        val salt = random.nextInt()
        val file = EavBlob.encrypt(key, uuid, salt, EavConstants.FLAG_BLOB, payload)

        val prefix = EavReader.parsePrefix(file)
        val header = EavReader.parseAndVerify(file, key)
        assertEquals(prefix.headerSize, header.headerSize)
        assertTrue(header.isBlob)
        assertEquals(1, header.chunks.size)
        assertEquals(payload.size + 16, header.chunks[0].size)
        assertEquals(header.headerSize.toLong(), header.chunks[0].offset)

        val decrypted = EavReader.decryptAll(header, key, file)
        assertEquals(1, decrypted.size)
        assertContentEquals(payload, decrypted[0])
    }

    @Test
    fun streamEncryptRejectsSizeMismatch() {
        val payload = ByteArray(100_000) { random.nextInt(256).toByte() }
        val salt = random.nextInt()
        // 声明 100_000 但只给 99_999 → 必须拒绝（防止截断上传绕过校验）
        assertFailsWith<EavFormatException> {
            EavBlob.encryptStream(
                key, uuid, salt, EavConstants.FLAG_BLOB, payload.size.toLong(),
                payload.copyOfRange(0, payload.size - 1).inputStream(),
                java.io.ByteArrayOutputStream(),
            )
        }
        // 多给字节同样拒绝
        assertFailsWith<EavFormatException> {
            EavBlob.encryptStream(
                key, uuid, salt, EavConstants.FLAG_BLOB, (payload.size - 1).toLong(),
                payload.inputStream(),
                java.io.ByteArrayOutputStream(),
            )
        }
        // 正常流式：与一次性加密结果一致（同 key/uuid/salt 下字节相同）
        val a = java.io.ByteArrayOutputStream().also {
            EavBlob.encryptStream(key, uuid, salt, EavConstants.FLAG_BLOB, payload.size.toLong(), payload.inputStream(), it)
        }.toByteArray()
        val b = EavBlob.encrypt(key, uuid, salt, EavConstants.FLAG_BLOB, payload)
        assertContentEquals(b, a)
    }

    @Test
    fun sampleFramingRoundtrip() {
        val s1 = SampleFraming.write(trackId = 0, keyframe = true, ptsUs = 0L, payload = ByteArray(100) { 1 })
        val s2 = SampleFraming.write(trackId = 1, keyframe = false, ptsUs = 41_708L, payload = ByteArray(7) { 2 })
        val s3 = SampleFraming.write(trackId = 0, keyframe = false, ptsUs = -42_000L, payload = ByteArray(0) { 3 })
        val reader = SampleFraming.Reader(s1 + s2 + s3)

        val r1 = reader.next()
        assertEquals(0, r1.trackId)
        assertEquals(true, r1.keyframe)
        assertEquals(0L, r1.ptsUs)
        assertEquals(100, r1.payload.size)

        val r2 = reader.next()
        assertEquals(1, r2.trackId)
        assertEquals(false, r2.keyframe)
        assertEquals(41_708L, r2.ptsUs)
        assertEquals(7, r2.payload.size)

        val r3 = reader.next()
        assertEquals(0, r3.trackId)
        assertEquals(-42_000L, r3.ptsUs) // 有符号 pts（ctts v1 可为负偏移）
        assertEquals(0, r3.payload.size)

        assertEquals(false, reader.hasNext())
    }

    @Test
    fun sampleFramingRejectsTruncation() {
        val s = SampleFraming.write(0, true, 0L, ByteArray(50))
        assertFailsWith<EavFormatException> { SampleFraming.Reader(s.copyOf(s.size - 10)).next() }
    }

    private fun assertTrue(condition: Boolean) {
        kotlin.test.assertTrue(condition)
    }
}
