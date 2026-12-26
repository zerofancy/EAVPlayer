package dev.eav.player.player

import dev.eav.core.EavConstants
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.format.ChunkEntry
import dev.eav.core.format.Codec
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import dev.eav.core.format.EavWriter
import dev.eav.core.format.SampleFraming
import dev.eav.core.format.TrackMeta
import java.security.SecureRandom

/** 测试用合成 EAV：2 轨 2 chunk，样本载荷与时间戳已知。 */
data class BuiltEav(
    val file: ByteArray,       // 完整 .eav 字节
    val logical: ByteArray,    // 逻辑明文视图 = header + chunk 明文
    val contentKey: ByteArray,
    val header: EavHeader,
    val chunkPlaintexts: List<ByteArray>,
    val samples: List<ExpectedSample>,
)

data class ExpectedSample(
    val trackId: Int,
    val keyframe: Boolean,
    val ptsUs: Long,
    val payload: ByteArray,
)

object TestEavBuilder {

    fun build(): BuiltEav {
        val random = SecureRandom()
        val key = ByteArray(32).also { random.nextBytes(it) }
        val uuid = ByteArray(16).also { random.nextBytes(it) }
        val salt = random.nextInt()

        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte())
        val tracks = listOf(
            TrackMeta(
                trackId = 0, codec = Codec.H264, timescale = 90000, durationTs = 900000,
                width = 640, height = 360, csd = sps + pps,
            ),
            TrackMeta(
                trackId = 1, codec = Codec.AAC, timescale = 48000, durationTs = 480000,
                sampleRate = 48000, channels = 2, csd = byteArrayOf(0x11, 0x90.toByte()),
            ),
        )

        // 已知样本（顺序 = 文件内顺序）
        val expected = listOf(
            ExpectedSample(0, true, 0L, ByteArray(100) { 1 }),
            ExpectedSample(1, true, 0L, ByteArray(50) { 2 }),
            ExpectedSample(0, false, 3753L, ByteArray(80) { 3 }),
            ExpectedSample(0, true, 40_000L, ByteArray(90) { 4 }),
            ExpectedSample(1, true, 40_000L, ByteArray(60) { 5 }),
        )
        val chunk0 = expected.subList(0, 3).map { SampleFraming.write(it.trackId, it.keyframe, it.ptsUs, it.payload) }
            .reduce { acc, bytes -> acc + bytes }
        val chunk1 = expected.subList(3, 5).map { SampleFraming.write(it.trackId, it.keyframe, it.ptsUs, it.payload) }
            .reduce { acc, bytes -> acc + bytes }
        val plains = listOf(chunk0, chunk1)

        val flags = EavConstants.FLAG_HAS_VIDEO or EavConstants.FLAG_HAS_AUDIO
        fun headerWith(entries: List<ChunkEntry>): ByteArray =
            EavWriter.buildHeader(EavHeader(flags, uuid, salt, 900_000, tracks, entries), key)

        // 两次构建定长一致（表项定长），第二次带上真实 offset
        val probe = headerWith(
            listOf(
                ChunkEntry(0, plains[0].size + 16, 0),
                ChunkEntry(0, plains[1].size + 16, 40_000),
            ),
        )
        val headerSize = probe.size
        val headerBytes = headerWith(
            listOf(
                ChunkEntry(headerSize.toLong(), plains[0].size + 16, 0),
                ChunkEntry((headerSize + plains[0].size + 16).toLong(), plains[1].size + 16, 40_000),
            ),
        )
        check(headerBytes.size == headerSize)

        val cipher = ChunkCipher(key, uuid, salt)
        val file = headerBytes + cipher.seal(0, chunk0) + cipher.seal(1, chunk1)
        val logical = headerBytes + chunk0 + chunk1
        return BuiltEav(file, logical, key, EavReader.parse(headerBytes), plains, expected)
    }

    /** 合成多 chunk EAV（每块 1s，含视频关键帧 + 音频帧 + 非关键帧），供 M3 预读/Seek/缓存测试。 */
    fun buildMultiChunk(chunkCount: Int): BuiltEav {
        require(chunkCount >= 2)
        val random = SecureRandom()
        val key = ByteArray(32).also { random.nextBytes(it) }
        val uuid = ByteArray(16).also { random.nextBytes(it) }
        val salt = random.nextInt()

        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte())
        val durationUs = chunkCount * 1_000_000L
        val tracks = listOf(
            TrackMeta(
                trackId = 0, codec = Codec.H264, timescale = 90000, durationTs = chunkCount * 90000L,
                width = 640, height = 360, csd = sps + pps,
            ),
            TrackMeta(
                trackId = 1, codec = Codec.AAC, timescale = 48000, durationTs = chunkCount * 48000L,
                sampleRate = 48000, channels = 2, csd = byteArrayOf(0x11, 0x90.toByte()),
            ),
        )

        val expected = ArrayList<ExpectedSample>()
        val plains = ArrayList<ByteArray>(chunkCount)
        for (i in 0 until chunkCount) {
            val baseUs = i * 1_000_000L
            val chunkSamples = listOf(
                ExpectedSample(0, true, baseUs, byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(256) { (i + 1).toByte() }),
                ExpectedSample(1, true, baseUs, ByteArray(128) { (i + 11).toByte() }),
                ExpectedSample(0, false, baseUs + 33_333L, byteArrayOf(0, 0, 0, 1, 0x41) + ByteArray(180) { (i + 21).toByte() }),
            )
            expected += chunkSamples
            plains += chunkSamples
                .map { SampleFraming.write(it.trackId, it.keyframe, it.ptsUs, it.payload) }
                .reduce { acc, b -> acc + b }
        }

        val flags = EavConstants.FLAG_HAS_VIDEO or EavConstants.FLAG_HAS_AUDIO
        fun headerWith(entries: List<ChunkEntry>): ByteArray =
            EavWriter.buildHeader(EavHeader(flags, uuid, salt, durationUs, tracks, entries), key)

        val probeEntries = plains.mapIndexed { i, p -> ChunkEntry(0L, p.size + 16, i * 1_000_000L) }
        val headerSize = headerWith(probeEntries).size
        var offset = headerSize.toLong()
        val realEntries = plains.mapIndexed { i, p ->
            val e = ChunkEntry(offset, p.size + 16, i * 1_000_000L)
            offset += p.size + 16L
            e
        }
        val headerBytes = headerWith(realEntries)
        check(headerBytes.size == headerSize)

        val cipher = ChunkCipher(key, uuid, salt)
        val fileOut = java.io.ByteArrayOutputStream()
        val logicalOut = java.io.ByteArrayOutputStream()
        fileOut.write(headerBytes)
        logicalOut.write(headerBytes)
        for (i in plains.indices) {
            fileOut.write(cipher.seal(i, plains[i]))
            logicalOut.write(plains[i])
        }
        return BuiltEav(
            file = fileOut.toByteArray(),
            logical = logicalOut.toByteArray(),
            contentKey = key,
            header = EavReader.parse(headerBytes),
            chunkPlaintexts = plains,
            samples = expected,
        )
    }

}
