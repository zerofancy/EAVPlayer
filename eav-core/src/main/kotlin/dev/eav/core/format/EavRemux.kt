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
 * - 按视频同步样本（stss）将视频轨切为 GOP 块 —— 每块以 IDR 起始，可独立解码（拖动 = 跳块）；
 * - 音频轨按时间戳归入对应视频 GOP 时间窗 `[chunkStartUs[i], chunkStartUs[i+1])`，
 *   避免源 MP4 `mdat` 音画非紧交错（例如音频集中写在文件前部）导致拖动时音画脱节与跨大量块扫描；
 * - 块内以视频 IDR 首帧起始，其余双轨样本按 `dtsUs` 稳定归并（严格保持单轨解码序与 B 帧依赖）；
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
        cover: CoverInput? = null,
    ): RemuxStats {
        val doc = Mp4Parser.parse(mp4)
        return mux(doc, mp4, contentKey, fileUuid, chunkSalt, output, cover)
    }

    fun mux(
        doc: Mp4Document,
        source: File,
        contentKey: ByteArray,
        fileUuid: ByteArray,
        chunkSalt: Int,
        output: OutputStream,
        cover: CoverInput? = null,
    ): RemuxStats {
        require(fileUuid.size == 16) { "file uuid must be 16 bytes" }

        val timescaleByTrack = doc.tracks.associate { it.trackId to it.timescale }
        fun ptsUs(sample: Mp4Sample): Long {
            val ts = timescaleByTrack[sample.trackId] ?: 1
            return if (ts > 0) sample.pts * 1_000_000L / ts else 0L
        }
        fun dtsUs(sample: Mp4Sample): Long {
            val ts = timescaleByTrack[sample.trackId] ?: 1
            return if (ts > 0) sample.dts * 1_000_000L / ts else 0L
        }

        // ---- 1 & 2. 按视频关键帧切 GOP，并按时间窗对齐归入音频样本 ----
        val videoTrack = doc.video
        val audioTrack = doc.audio
        val groups = ArrayList<MutableList<Mp4Sample>>()

        if (videoTrack != null && videoTrack.samples.isNotEmpty()) {
            val videoGroups = ArrayList<ArrayList<Mp4Sample>>()
            var current = ArrayList<Mp4Sample>()
            for (sample in videoTrack.samples) {
                if (sample.keyframe && current.isNotEmpty()) {
                    videoGroups.add(current)
                    current = ArrayList()
                }
                current.add(sample)
            }
            if (current.isNotEmpty()) videoGroups.add(current)

            val videoGroupStarts = LongArray(videoGroups.size) { i ->
                videoGroups[i].minOf { ptsUs(it) }
            }
            val audioGroups = Array(videoGroups.size) { ArrayList<Mp4Sample>() }
            if (audioTrack != null && audioTrack.samples.isNotEmpty()) {
                var g = 0
                for (a in audioTrack.samples) {
                    val aPts = ptsUs(a)
                    while (g + 1 < videoGroups.size && aPts >= videoGroupStarts[g + 1]) {
                        g++
                    }
                    audioGroups[g].add(a)
                }
            }

            // 块内合并：首样本固定为视频首帧（块 1..n 必为 IDR），其余样本按 dtsUs 稳定归并
            for (i in videoGroups.indices) {
                val vg = videoGroups[i]
                val ag = audioGroups[i]
                val merged = ArrayList<Mp4Sample>(vg.size + ag.size)
                merged.add(vg[0])
                var vi = 1
                var ai = 0
                while (vi < vg.size && ai < ag.size) {
                    if (dtsUs(vg[vi]) <= dtsUs(ag[ai])) {
                        merged.add(vg[vi++])
                    } else {
                        merged.add(ag[ai++])
                    }
                }
                while (vi < vg.size) merged.add(vg[vi++])
                while (ai < ag.size) merged.add(ag[ai++])
                groups.add(merged)
            }
        } else if (audioTrack != null && audioTrack.samples.isNotEmpty()) {
            groups.add(ArrayList(audioTrack.samples))
        }

        if (groups.isEmpty()) throw EavFormatException("mp4 没有可封装的样本")
        // 每块起始展示时间 = 块内最小 pts（音频已按 >= videoGroupStarts[i] 归桶，块 1..n 保持单调）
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

        // ---- 4. 头部（offset 依赖 headerSize 与可选内嵌封面，两次构建定长一致）----
        var flags = 0
        if (doc.video != null) flags = flags or EavConstants.FLAG_HAS_VIDEO
        if (doc.audio != null) flags = flags or EavConstants.FLAG_HAS_AUDIO
        val encryptedCover = cover?.let { EavCover.encrypt(contentKey, fileUuid, it.bytes) }
        val trackMetas = doc.tracks.map { it.toTrackMeta() }
        val totalDurationUs = doc.tracks.maxOf { it.durationUs }

        fun buildHeader(headerSize: Long): ByteArray {
            val coverEntry = if (cover != null && encryptedCover != null) {
                CoverEntry(headerSize, encryptedCover.size, cover.mime)
            } else {
                null
            }
            val entries = ArrayList<ChunkEntry>(groups.size)
            var offset = headerSize + (encryptedCover?.size?.toLong() ?: 0L)
            for (i in groups.indices) {
                entries += ChunkEntry(offset, plainSizes[i] + 16, chunkStarts[i])
                offset += plainSizes[i] + 16
            }
            return EavWriter.buildHeader(
                EavHeader(flags, fileUuid, chunkSalt, totalDurationUs, trackMetas, entries, cover = coverEntry),
                contentKey,
            )
        }
        val probe = buildHeader(0)
        val header = buildHeader(probe.size.toLong())
        check(header.size == probe.size)

        // ---- 5. 写出：头 + 可选内嵌封面 + 逐块加密 ----
        output.write(header)
        if (encryptedCover != null) {
            output.write(encryptedCover)
        }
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
            outputBytes = header.size.toLong() +
                (encryptedCover?.size?.toLong() ?: 0L) +
                groups.indices.sumOf { plainSizes[it].toLong() + 16 },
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
