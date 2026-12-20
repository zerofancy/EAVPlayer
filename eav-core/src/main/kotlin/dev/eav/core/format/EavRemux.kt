package dev.eav.core.format

import dev.eav.core.EavConstants
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.mp4.Mp4Document
import dev.eav.core.mp4.Mp4Parser
import dev.eav.core.mp4.Mp4Sample
import dev.eav.core.mp4.Mp4Track
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

/** remux 结果统计（CLI 打印 / 测试断言用）。 */
data class RemuxStats(
    val tracks: Int,
    val chunks: Int,
    val videoSamples: Int,
    val audioSamples: Int,
    val keyframeChunks: Int,
    val durationUs: Long,
    val headerSize: Int,
    val outputBytes: Long,
)

/**
 * MP4 → EAV remux（M1c）：不重编码，只重新封装。
 *
 * - 样本按文件偏移（存储/解码交错序）合并双轨；
 * - 遇到视频同步样本（stss）即开启新 chunk —— 每块以 IDR 起始，可独立解码（拖动 = 跳块）；
 * - chunk 明文 = 样本分帧序列 [trackId|flags|ptsUs|len|payload]；视频 payload 从 AVCC
 *   （长度前缀）转为 Annex-B（起始码分隔）后入库，与 csd 形态一致，解码器可直接消费；
 * - 逐 chunk AES-256-GCM 加密，头部含轨信息（csd：Annex-B SPS/PPS、AudioSpecificConfig）与 chunk 表。
 *
 * 已知限制：忽略 elst（edit list），每轨单 sample description（见 Mp4Parser 注释）。
 */
object EavRemux {

    fun mux(
        mp4: File,
        contentKey: ByteArray,
        fileUuid: ByteArray,
        chunkSalt: Int,
        output: OutputStream,
    ): RemuxStats {
        val doc = Mp4Parser.parse(mp4)
        return mux(doc, mp4, contentKey, fileUuid, chunkSalt, output)
    }

    fun mux(
        doc: Mp4Document,
        source: File,
        contentKey: ByteArray,
        fileUuid: ByteArray,
        chunkSalt: Int,
        output: OutputStream,
    ): RemuxStats {
        require(fileUuid.size == 16) { "file uuid must be 16 bytes" }

        // ---- 1. 双轨按存储偏移合并（交错解码序）----
        val ordered: List<Mp4Sample> = doc.tracks
            .flatMap { it.samples }
            .sortedBy { it.offset }

        // ---- 2. 按视频关键帧分 chunk（新块以 IDR 起始）----
        val timescaleByTrack = doc.tracks.associate { it.trackId to it.timescale }
        fun ptsUs(sample: Mp4Sample): Long {
            val ts = timescaleByTrack[sample.trackId] ?: 1
            return if (ts > 0) sample.pts * 1_000_000L / ts else 0L
        }
        val groups = ArrayList<MutableList<Mp4Sample>>()
        var current = ArrayList<Mp4Sample>()
        var videoSamplesSeen = 0
        for (sample in ordered) {
            if (sample.trackId == Mp4Document.VIDEO_TRACK && sample.keyframe && videoSamplesSeen > 0) {
                if (current.isNotEmpty()) {
                    groups.add(current)
                    current = ArrayList()
                }
            }
            current.add(sample)
            if (sample.trackId == Mp4Document.VIDEO_TRACK) videoSamplesSeen++
        }
        if (current.isNotEmpty()) groups.add(current)
        if (groups.isEmpty()) throw EavFormatException("mp4 没有可封装的样本")
        // 每块起始展示时间 = 块内最小 pts（用于 seek 二分）
        val chunkStarts = groups.map { group -> group.minOf { ptsUs(it) } }

        // ---- 3. 各 chunk 明文大小（分帧 14B 头 + 载荷）----
        // 视频载荷入库前把 AVCC（长度前缀）转成 Annex-B（起始码分隔）：
        // 容器内 csd 与样本统一为 Annex-B，解码器可直接消费（与 Media3 Mp4Extractor 输出一致）。
        val nalLengthSizeByTrack = doc.tracks.associate { it.trackId to it.nalLengthSize }
        fun payloadOf(raf: RandomAccessFile, sample: Mp4Sample): ByteArray {
            val raw = ByteArray(sample.size)
            raf.seek(sample.offset)
            raf.readFully(raw)
            val nls = nalLengthSizeByTrack[sample.trackId] ?: 0
            return if (nls > 0) Mp4Parser.avccSampleToAnnexB(raw, nls) else raw
        }
        val plainSizes = ArrayList<Int>(groups.size)
        RandomAccessFile(source, "r").use { raf ->
            for (g in groups) {
                plainSizes += g.sumOf { SAMPLE_HEADER + payloadOf(raf, it).size.toLong() }.toInt()
            }
        }

        // ---- 4. 头部（offset 依赖 headerSize，两次构建定长一致）----
        var flags = 0
        if (doc.video != null) flags = flags or EavConstants.FLAG_HAS_VIDEO
        if (doc.audio != null) flags = flags or EavConstants.FLAG_HAS_AUDIO
        val trackMetas = doc.tracks.map { it.toTrackMeta() }
        val totalDurationUs = doc.tracks.maxOf { it.durationUs }

        fun buildHeader(headerSize: Long): ByteArray {
            val entries = ArrayList<ChunkEntry>(groups.size)
            var offset = headerSize
            for (i in groups.indices) {
                entries += ChunkEntry(offset, plainSizes[i] + 16, chunkStarts[i])
                offset += plainSizes[i] + 16
            }
            return EavWriter.buildHeader(
                EavHeader(flags, fileUuid, chunkSalt, totalDurationUs, trackMetas, entries),
                contentKey,
            )
        }
        val probe = buildHeader(0)
        val header = buildHeader(probe.size.toLong())
        check(header.size == probe.size)

        // ---- 5. 写出：头 + 逐块加密 ----
        output.write(header)
        val cipher = ChunkCipher(contentKey, fileUuid, chunkSalt)
        var videoSamples = 0
        var audioSamples = 0
        RandomAccessFile(source, "r").use { raf ->
            for (i in groups.indices) {
                val group = groups[i]
                val plain = ByteArray(plainSizes[i])
                var pos = 0
                for (sample in group) {
                    val payload = payloadOf(raf, sample)
                    val framed = SampleFraming.write(sample.trackId, sample.keyframe, ptsUs(sample), payload)
                    framed.copyInto(plain, pos)
                    pos += framed.size
                    if (sample.trackId == Mp4Document.VIDEO_TRACK) videoSamples++ else audioSamples++
                }
                check(pos == plain.size)
                output.write(cipher.seal(i, plain))
            }
        }
        // 除块 0 外，每块都应以视频关键帧起始（分组构造保证；音频独占块除外）
        val keyframeChunks = groups.drop(1).count { g ->
            g.first().trackId == Mp4Document.VIDEO_TRACK && g.first().keyframe
        }

        return RemuxStats(
            tracks = doc.tracks.size,
            chunks = groups.size,
            videoSamples = videoSamples,
            audioSamples = audioSamples,
            keyframeChunks = keyframeChunks,
            durationUs = totalDurationUs,
            headerSize = header.size,
            outputBytes = header.size.toLong() + groups.indices.sumOf { plainSizes[it].toLong() + 16 },
        )
    }

    private const val SAMPLE_HEADER = 14 // trackId(1) + flags(1) + ptsUs(8) + length(4)

    private fun Mp4Track.toTrackMeta(): TrackMeta = TrackMeta(
        trackId = trackId,
        codec = codec,
        timescale = timescale,
        durationTs = durationTs,
        width = width,
        height = height,
        sampleRate = sampleRate,
        channels = channels,
        csd = csd,
    )
}
