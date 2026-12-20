package dev.eav.player.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import dev.eav.core.EavConstants
import dev.eav.core.format.EavHeader
import dev.eav.core.format.EavReader
import java.io.EOFException
import java.io.IOException

/**
 * EAV 自定义 Extractor（M2 实现）。
 *
 * 数据来源是 [EavDataSource] 呈现的"逻辑明文文件"，本类只做纯解析：
 * 1. 读明文头 → 为每轨输出 [Format]（csd 来自 track 记录：Annex-B SPS/PPS、ASC）→ endTracks
 * 2. 输出 [EavSeekMap]：chunk 表 startUs 二分 → 逻辑字节偏移
 * 3. 逐样本读 14 字节分帧头 + payload → sampleData/sampleMetadata（pts、关键帧标志）
 *
 * seek(position, timeUs)：media3 保证之后的输入从 position（逻辑字节偏移）开始；
 * 我们的 SeekMap 只返回块首偏移，因此非 0 position 时输入必在某 chunk 首，顺序读即可；
 * position == 0 表示回到流首，需要重读头。
 */
class EavExtractor : Extractor {

    private var output: ExtractorOutput? = null
    private var headerDone = false
    private var trackOutputs: Map<Int, TrackOutput> = emptyMap()

    override fun sniff(input: ExtractorInput): Boolean = try {
        val magic = ByteArray(4)
        input.peekFully(magic, 0, magic.size, /* allowEndOfInput = */ false)
        magic.contentEquals(EavConstants.MAGIC)
    } catch (e: EOFException) {
        false
    }

    override fun init(output: ExtractorOutput) {
        this.output = output
    }

    override fun seek(position: Long, timeUs: Long) {
        if (position == 0L) headerDone = false // 回到流首 → 重读头
    }

    @Throws(IOException::class)
    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val output = this.output ?: throw IOException("init() not called")
        if (!headerDone) {
            readHeader(input, output)
            headerDone = true
            return Extractor.RESULT_CONTINUE
        }
        return readSample(input)
    }

    override fun release() = Unit

    // ------------------------------------------------------------------

    private fun readHeader(input: ExtractorInput, output: ExtractorOutput) {
        val prefix = ByteArray(EavConstants.PREFIX_SIZE)
        input.readFully(prefix, 0, prefix.size, /* allowEndOfInput = */ false)
        val p = EavReader.parsePrefix(prefix)
        if (p.headerSize < EavConstants.PREFIX_SIZE || p.headerSize > MAX_HEADER) {
            throw IOException("implausible header size ${p.headerSize}")
        }
        val rest = ByteArray(p.headerSize - EavConstants.PREFIX_SIZE)
        input.readFully(rest, 0, rest.size, /* allowEndOfInput = */ false)
        // 无 MAC 校验：完整性由 EavDataSource 打开文件时负责（它持有 contentKey）
        val header = try {
            EavReader.parse(prefix + rest)
        } catch (e: Exception) {
            throw IOException("EAV header parse failed: ${e.message}", e)
        }

        val outputs = HashMap<Int, TrackOutput>(header.tracks.size)
        var publicId = 0 // 与 Mp4Extractor 对齐：先 audio 后 video 的递增 id
        for (track in header.tracks.sortedBy { if (it.trackId == VIDEO_TRACK_ID) 1 else 0 }) {
            val format = buildFormat(track.trackId, header) ?: continue // OTHER 编码不支持，跳过
            val trackType = if (track.trackId == VIDEO_TRACK_ID) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
            // Mp4Extractor 按 trak 顺序（本片 audio 在前）分配 id0,1 —— 保持一致
            val trackOutput = output.track(publicId++, trackType)
            trackOutput.format(format)
            outputs[track.trackId] = trackOutput
        }
        if (outputs.isEmpty()) throw IOException("EAV 文件没有可解码的轨道")
        output.endTracks()
        output.seekMap(EavSeekMap(header))
        trackOutputs = outputs
    }

    private fun readSample(input: ExtractorInput): Int {
        val head = ByteArray(SAMPLE_HEADER_SIZE)
        try {
            input.readFully(head, 0, head.size, /* allowEndOfInput = */ false)
        } catch (e: EOFException) {
            return Extractor.RESULT_END_OF_INPUT // 干净的流尾
        }
        val trackId = head[0].toInt() and 0xff
        val keyframe = (head[1].toInt() and SampleFramingFlags.KEYFRAME) != 0
        var ptsUs = 0L
        for (i in 0 until 8) ptsUs = (ptsUs shl 8) or (head[2 + i].toLong() and 0xff)
        var length = 0
        for (i in 0 until 4) length = (length shl 8) or (head[10 + i].toInt() and 0xff)
        if (length < 0 || length > MAX_SAMPLE) {
            throw IOException("bad sample length $length")
        }

        val trackOutput = trackOutputs[trackId]
            ?: throw IOException("sample references unknown track $trackId")

        val payload = ByteArray(length)
        try {
            input.readFully(payload, 0, length, /* allowEndOfInput = */ false)
        } catch (e: EOFException) {
            throw IOException("truncated sample payload (length=$length)", e)
        }
        trackOutput.sampleData(ParsableByteArray(payload), payload.size)
        trackOutput.sampleMetadata(
            ptsUs,
            if (keyframe) C.BUFFER_FLAG_KEY_FRAME else 0,
            length,
            /* offset = */ 0,
            /* cryptoData = */ null,
        )
        return Extractor.RESULT_CONTINUE
    }

    private fun buildFormat(trackId: Int, header: EavHeader): Format? {
        val track = header.tracks.firstOrNull { it.trackId == trackId } ?: return null
        // 字段尽量与 Mp4Extractor 对齐（对照实验发现的差异：id/container/language 等）
        val builder = Format.Builder().setLanguage("und")
        return when {
            track.trackId == VIDEO_TRACK_ID && track.codec == dev.eav.core.format.Codec.H264 ->
                builder.setSampleMimeType(MimeTypes.VIDEO_H264)
                    .setContainerMimeType("video/mp4")
                    .setWidth(track.width).setHeight(track.height)
                    .setInitializationData(splitAnnexB(track.csd))
                    .build()

            track.trackId == VIDEO_TRACK_ID && track.codec == dev.eav.core.format.Codec.H265 ->
                // Android MediaCodec video/hevc 要求 VPS+SPS+PPS 拼在单个 csd-0（与 Media3 HevcConfig 一致）
                builder.setSampleMimeType(MimeTypes.VIDEO_H265)
                    .setContainerMimeType("video/mp4")
                    .setWidth(track.width).setHeight(track.height)
                    .setInitializationData(listOf(track.csd))
                    .build()

            track.trackId == AUDIO_TRACK_ID && track.codec == dev.eav.core.format.Codec.AAC ->
                builder.setSampleMimeType(MimeTypes.AUDIO_AAC)
                    .setContainerMimeType("video/mp4")
                    .setSampleRate(track.sampleRate).setChannelCount(track.channels)
                    .setInitializationData(listOf(track.csd))
                    .build()

            else -> null
        }
    }

    /**
     * Annex-B csd → 按 NALU 拆分的初始化缓冲列表（SPS、PPS…，起始码保留在缓冲开头）。
     * 与 Mp4Extractor 输出的 csd-0/csd-1 结构一致，解码器（如 c2.goldfish.h264）要求
     * csd 形态与样本字节格式匹配（样本已由 remux 转为 Annex-B）。
     */
    private fun splitAnnexB(csd: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 <= csd.size) {
            val codeLen = when {
                i + 4 <= csd.size &&
                    csd[i] == 0.toByte() && csd[i + 1] == 0.toByte() &&
                    csd[i + 2] == 0.toByte() && csd[i + 3] == 1.toByte() -> 4
                csd[i] == 0.toByte() && csd[i + 1] == 0.toByte() && csd[i + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (codeLen > 0) {
                starts += i
                i += codeLen
            } else {
                i++
            }
        }
        if (starts.isEmpty()) return listOf(csd) // 无起始码：原样单缓冲
        return starts.mapIndexed { idx, start ->
            val end = if (idx + 1 < starts.size) starts[idx + 1] else csd.size
            csd.copyOfRange(start, end)
        }
    }

    private object SampleFramingFlags {
        const val KEYFRAME = 1
    }

    companion object {
        const val VIDEO_TRACK_ID = 0
        const val AUDIO_TRACK_ID = 1
        private const val SAMPLE_HEADER_SIZE = 14 // trackId(1)+flags(1)+ptsUs(8)+length(4)
        private const val MAX_HEADER = 64 * 1024 * 1024
        private const val MAX_SAMPLE = 64 * 1024 * 1024

        val FACTORY = ExtractorsFactory { arrayOf(EavExtractor()) }
    }
}

/**
 * chunk 表 SeekMap：timeUs 二分到目标块 → 逻辑字节偏移
 * （= headerSize + 前面所有块的明文长度之和）。
 */
class EavSeekMap(private val header: EavHeader) : SeekMap {

    private val startsUs: LongArray
    private val startsPos: LongArray

    init {
        val n = header.chunks.size
        startsUs = LongArray(n)
        startsPos = LongArray(n)
        var pos = header.headerSize.toLong()
        for (i in 0 until n) {
            startsUs[i] = header.chunks[i].startUs
            startsPos[i] = pos
            pos += header.chunks[i].size - 16L
        }
    }

    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = header.totalDurationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        // 最后一个 startUs <= timeUs 的块（无则块 0）
        var lo = 0
        var hi = startsUs.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (startsUs[mid] <= timeUs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return SeekMap.SeekPoints(SeekPoint(startsUs[ans], startsPos[ans]))
    }
}
