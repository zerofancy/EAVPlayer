package dev.eav.core.mp4

import dev.eav.core.format.Codec
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

/**
 * 最小 MP4 解封装器（M1c remux 用）：
 * 只解析样本管线所需的 box —— moov(trak/mdia/minf/stbl)：
 * stsd（codec + csd + 尺寸）、stts、ctts、stss、stsc、stsz、stco/co64、mdhd。
 *
 * 已知限制（v0，见 docs/MILESTONES.md M1c）：
 * - 忽略 elst（edit list，AAC priming 等造成的 ≤21ms 偏移不校正）
 * - 每轨只取第一个 sample description（stsc 的 desc index >1 不支持）
 * - hint/元数据轨跳过
 */
class Mp4Exception(message: String) : Exception(message)

/** 单个样本：offset 为文件内绝对字节偏移（存储序信息）。 */
class Mp4Sample(
    val trackId: Int,
    val offset: Long,
    val size: Int,
    val dts: Long,
    val pts: Long,
    val keyframe: Boolean,
)

class Mp4Track(
    val trackId: Int,
    val handler: String, // "vide" / "soun"
    val codec: Codec,
    val timescale: Int,
    val durationTs: Long,
    val width: Int,
    val height: Int,
    val sampleRate: Int,
    val channels: Int,
    val csd: ByteArray,
    val samples: List<Mp4Sample>,
    /** 视频样本 AVCC 长度前缀字节数（avcC/hvcC 的 lengthSizeMinusOne+1）；非视频为 0 */
    val nalLengthSize: Int = 0,
) {
    val durationUs: Long get() = if (timescale > 0) durationTs * 1_000_000L / timescale else 0
    fun ptsUs(pts: Long): Long = if (timescale > 0) pts * 1_000_000L / timescale else 0
}

class Mp4Document(val tracks: List<Mp4Track>) {
    val video: Mp4Track? get() = tracks.firstOrNull { it.trackId == VIDEO_TRACK }
    val audio: Mp4Track? get() = tracks.firstOrNull { it.trackId == AUDIO_TRACK }

    companion object {
        const val VIDEO_TRACK = 0
        const val AUDIO_TRACK = 1
    }
}

object Mp4Parser {

    private val FOURCC = Charset.forName("ISO-8859-1")

    private class Box(val type: String, val bodyStart: Int, val end: Int)

    fun parse(file: File): Mp4Document {
        val moov = RandomAccessFile(file, "r").use { raf -> readTopLevelBox(raf, "moov") }
            ?: throw Mp4Exception("mp4 中找不到 moov box")
        val moovChildren = childrenOf(moov, 0, moov.size)

        var videoTrack: Mp4Track? = null
        var audioTrack: Mp4Track? = null
        for (box in moovChildren) {
            if (box.type != "trak") continue
            val track = parseTrak(moov, box) ?: continue
            when (track.handler) {
                "vide" -> if (videoTrack == null) videoTrack = track
                "soun" -> if (audioTrack == null) audioTrack = track
            }
        }
        val tracks = listOfNotNull(videoTrack, audioTrack)
        if (tracks.isEmpty()) throw Mp4Exception("moov 中没有可用的 vide/soun 轨")
        return Mp4Document(tracks)
    }

    // ------------------------------------------------------------------
    // box 工具
    // ------------------------------------------------------------------

    /** 顺序读取顶层 box，返回指定类型的内容（不含 box 头）。 */
    private fun readTopLevelBox(raf: RandomAccessFile, want: String): ByteArray? {
        var pos = 0L
        val fileLen = raf.length()
        while (pos + 8 <= fileLen) {
            raf.seek(pos)
            val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = readType(raf)
            var headerLen = 8L
            var size = size32
            if (size32 == 1L) {
                size = raf.readLong()
                headerLen = 16L
            } else if (size32 == 0L) {
                size = fileLen - pos
            }
            if (size < headerLen) throw Mp4Exception("box $type 长度非法: $size")
            if (type == want) {
                val body = ByteArray((size - headerLen).toInt())
                raf.readFully(body)
                return body
            }
            pos += size
        }
        return null
    }

    private fun readType(raf: RandomAccessFile): String {
        val b = ByteArray(4)
        raf.readFully(b)
        return String(b, FOURCC)
    }

    /** 解析子 box 列表（32 位长度）。 */
    private fun childrenOf(data: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var pos = from
        while (pos + 8 <= to) {
            val size = readU32(data, pos).toInt() // moov 内子 box 必然 < 2GiB
            val type = String(data, pos + 4, 4, FOURCC)
            if (size < 8) throw Mp4Exception("子 box $type 长度非法: $size")
            if (pos + size > to) {
                // 容错：截断的尾部 box 直接忽略
                break
            }
            out += Box(type, pos + 8, pos + size)
            pos += size
        }
        return out
    }

    private fun child(data: ByteArray, from: Int, to: Int, type: String): Box? =
        childrenOf(data, from, to).firstOrNull { it.type == type }

    private fun readU32(data: ByteArray, at: Int): Long =
        ((data[at].toLong() and 0xFF) shl 24) or
            ((data[at + 1].toLong() and 0xFF) shl 16) or
            ((data[at + 2].toLong() and 0xFF) shl 8) or
            (data[at + 3].toLong() and 0xFF)

    private fun readI32(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 24) or
            ((data[at + 1].toInt() and 0xFF) shl 16) or
            ((data[at + 2].toInt() and 0xFF) shl 8) or
            (data[at + 3].toInt() and 0xFF)

    private fun readU16(data: ByteArray, at: Int): Int =
        ((data[at].toInt() and 0xFF) shl 8) or (data[at + 1].toInt() and 0xFF)

    // ------------------------------------------------------------------
    // trak
    // ------------------------------------------------------------------

    private fun parseTrak(moov: ByteArray, trak: Box): Mp4Track? {
        val mdia = child(moov, trak.bodyStart, trak.end, "mdia") ?: return null
        val mdhd = child(moov, mdia.bodyStart, mdia.end, "mdhd") ?: return null
        val hdlr = child(moov, mdia.bodyStart, mdia.end, "hdlr") ?: return null
        val handler = String(moov, hdlr.bodyStart + 8, 4, FOURCC)
        if (handler != "vide" && handler != "soun") return null // hint/元数据轨跳过

        val version = moov[mdhd.bodyStart].toInt() and 0xFF
        val timescale: Int
        val durationTs: Long
        if (version == 0) {
            timescale = readI32(moov, mdhd.bodyStart + 12)
            durationTs = readU32(moov, mdhd.bodyStart + 16)
        } else {
            timescale = readI32(moov, mdhd.bodyStart + 20)
            durationTs = readU64(moov, mdhd.bodyStart + 24)
        }
        if (timescale <= 0) throw Mp4Exception("timescale 非法: $timescale")

        val minf = child(moov, mdia.bodyStart, mdia.end, "minf") ?: return null
        val stbl = child(moov, minf.bodyStart, minf.end, "stbl") ?: return null
        val stblBoxes = childrenOf(moov, stbl.bodyStart, stbl.end)
        fun stblBox(type: String): Box? = stblBoxes.firstOrNull { it.type == type }

        val stsd = stblBox("stsd") ?: return null
        val entry = firstSampleEntry(moov, stsd) ?: return null

        val trackId = if (handler == "vide") Mp4Document.VIDEO_TRACK else Mp4Document.AUDIO_TRACK
        val codec: Codec
        var width = 0
        var height = 0
        var sampleRate = 0
        var channels = 0
        var csd = ByteArray(0)
        var nalLengthSize = 0

        when (entry.type) {
            "avc1", "avc3" -> {
                codec = Codec.H264
                width = readU16(moov, entry.contentStart + 24)
                height = readU16(moov, entry.contentStart + 26)
                val avcC = child(moov, entry.contentStart + 78, entry.end, "avcC")
                    ?: throw Mp4Exception("avc1 轨缺少 avcC")
                csd = avcCToAnnexB(moov, avcC)
                nalLengthSize = (moov[avcC.bodyStart + 4].toInt() and 0x03) + 1 // lengthSizeMinusOne
            }
            "hvc1", "hev1" -> {
                codec = Codec.H265
                width = readU16(moov, entry.contentStart + 24)
                height = readU16(moov, entry.contentStart + 26)
                val hvcC = child(moov, entry.contentStart + 78, entry.end, "hvcC")
                    ?: throw Mp4Exception("hvc1 轨缺少 hvcC")
                csd = hvcCToAnnexB(moov, hvcC)
                nalLengthSize = (moov[hvcC.bodyStart + 21].toInt() and 0x03) + 1 // lengthSizeMinusOne
            }
            "mp4a" -> {
                codec = Codec.AAC
                channels = readU16(moov, entry.contentStart + 16)
                sampleRate = readU16(moov, entry.contentStart + 24) // 16.16 fixed 的高 16 位
                csd = child(moov, entry.contentStart + 28, entry.end, "esds")
                    ?.let { esdsToAudioSpecificConfig(moov, it) } ?: ByteArray(0)
            }
            else -> {
                codec = Codec.OTHER // 保留轨道信息，csd 为空（客户端可能无法解码）
            }
        }

        // ---- 样本表 ----
        val stts = stblBox("stts") ?: throw Mp4Exception("缺少 stts")
        val stsc = stblBox("stsc") ?: throw Mp4Exception("缺少 stsc")
        val stsz = stblBox("stsz") ?: throw Mp4Exception("缺少 stsz")
        val stco = stblBox("stco") ?: stblBox("co64") ?: throw Mp4Exception("缺少 stco/co64")
        val ctts = stblBox("ctts")
        val stss = stblBox("stss")

        val deltas = expandStts(moov, stts)
        val sizes = readStsz(moov, stsz)
        val sampleCount = sizes.size
        if (deltas.size != sampleCount) {
            throw Mp4Exception("stts(${deltas.size}) 与 stsz($sampleCount) 样本数不一致")
        }
        val chunkOffsets = readChunkOffsets(moov, stco)
        val samplesPerChunk = expandStsc(moov, stsc, chunkOffsets.size)
        val ptsOffsets = if (ctts != null) expandCtts(moov, ctts, sampleCount) else null
        val syncSet = if (stss != null) readStss(moov, stss) else null

        // 重建样本：按 chunk 顺序（= 存储序 = 解码序）铺开
        val out = ArrayList<Mp4Sample>(sampleCount)
        var sampleIdx = 0
        var dts = 0L
        for (chunk in chunkOffsets.indices) {
            var byteOffset = chunkOffsets[chunk]
            val n = samplesPerChunk[chunk]
            for (k in 0 until n) {
                if (sampleIdx >= sampleCount) throw Mp4Exception("stsc 声明的样本数超过 stsz")
                val size = sizes[sampleIdx]
                val pts = dts + (ptsOffsets?.get(sampleIdx) ?: 0L)
                val keyframe = handler != "vide" || syncSet == null || (sampleIdx + 1) in syncSet
                out += Mp4Sample(trackId, byteOffset, size, dts, pts, keyframe)
                byteOffset += size
                dts += deltas[sampleIdx]
                sampleIdx++
            }
        }
        if (sampleIdx != sampleCount) {
            throw Mp4Exception("stsc 与 stsz 样本数不一致: $sampleIdx vs $sampleCount")
        }

        return Mp4Track(
            trackId = trackId, handler = handler, codec = codec,
            timescale = timescale, durationTs = durationTs,
            width = width, height = height,
            sampleRate = sampleRate, channels = channels,
            csd = csd, samples = out,
            nalLengthSize = nalLengthSize,
        )
    }

    private fun readU64(data: ByteArray, at: Int): Long =
        (readU32(data, at) shl 32) or readU32(data, at + 4)

    // ------------------------------------------------------------------
    // 样本表展开
    // ------------------------------------------------------------------

    private fun expandStts(data: ByteArray, box: Box): IntArray {
        val count = readU32(data, box.bodyStart + 4).toInt()
        val result = ArrayList<Int>(count * 2)
        var pos = box.bodyStart + 8
        repeat(count) {
            val n = readU32(data, pos).toInt()
            val delta = readU32(data, pos + 4).toInt()
            repeat(n) { result.add(delta) }
            pos += 8
        }
        return result.toIntArray()
    }

    private fun readStsz(data: ByteArray, box: Box): IntArray {
        val fixed = readU32(data, box.bodyStart + 4).toInt()
        val count = readU32(data, box.bodyStart + 8).toInt()
        if (fixed != 0) return IntArray(count) { fixed }
        val out = IntArray(count)
        var pos = box.bodyStart + 12
        for (i in 0 until count) {
            out[i] = readU32(data, pos).toInt()
            pos += 4
        }
        return out
    }

    private fun readChunkOffsets(data: ByteArray, box: Box): LongArray {
        val count = readU32(data, box.bodyStart + 4).toInt()
        val out = LongArray(count)
        val isCo64 = box.type == "co64"
        var pos = box.bodyStart + 8
        for (i in 0 until count) {
            out[i] = if (isCo64) readU64(data, pos) else readU32(data, pos)
            pos += if (isCo64) 8 else 4
        }
        return out
    }

    private fun expandStsc(data: ByteArray, box: Box, chunkCount: Int): IntArray {
        val count = readU32(data, box.bodyStart + 4).toInt()
        val firstChunks = IntArray(count)
        val samplesPer = IntArray(count)
        var pos = box.bodyStart + 8
        for (i in 0 until count) {
            firstChunks[i] = readU32(data, pos).toInt()
            samplesPer[i] = readU32(data, pos + 4).toInt()
            pos += 12 // first_chunk + samples_per_chunk + sample_desc_index
        }
        val out = IntArray(chunkCount)
        var run = 0
        for (chunk in 0 until chunkCount) {
            val chunkNo = chunk + 1 // stsc 为 1-based
            while (run + 1 < count && firstChunks[run + 1] <= chunkNo) run++
            out[chunk] = samplesPer[run]
        }
        return out
    }

    private fun expandCtts(data: ByteArray, box: Box, sampleCount: Int): LongArray {
        val version = data[box.bodyStart].toInt() and 0xFF
        val count = readU32(data, box.bodyStart + 4).toInt()
        val out = LongArray(sampleCount)
        var idx = 0
        var pos = box.bodyStart + 8
        repeat(count) {
            val n = readU32(data, pos).toInt()
            val raw = readI32(data, pos + 4)
            val offset = if (version == 1) raw.toLong() else raw.toLong() and 0xFFFFFFFFL
            repeat(n) { if (idx < sampleCount) out[idx++] = offset }
            pos += 8
        }
        return out
    }

    private fun readStss(data: ByteArray, box: Box): Set<Int> {
        val count = readU32(data, box.bodyStart + 4).toInt()
        val out = HashSet<Int>(count)
        var pos = box.bodyStart + 8
        repeat(count) {
            out += readU32(data, pos).toInt() // 1-based
            pos += 4
        }
        return out
    }

    // ------------------------------------------------------------------
    // stsd / csd
    // ------------------------------------------------------------------

    private class SampleEntry(val type: String, val contentStart: Int, val end: Int)

    private fun firstSampleEntry(data: ByteArray, stsd: Box): SampleEntry? {
        val entryCount = readU32(data, stsd.bodyStart + 4).toInt()
        if (entryCount < 1) return null
        val start = stsd.bodyStart + 8
        val size = readU32(data, start).toInt()
        val type = String(data, start + 4, 4, FOURCC)
        return SampleEntry(type, start + 8, start + size)
    }

    /** avcC → Annex-B（起始码分隔的 SPS/PPS），可直接做 MediaFormat csd-0。 */
    private fun avcCToAnnexB(data: ByteArray, box: Box): ByteArray {
        var pos = box.bodyStart
        val end = box.end
        if (pos + 7 > end) throw Mp4Exception("avcC 过短")
        val numSps = data[pos + 5].toInt() and 0x1F
        pos += 6
        val out = java.io.ByteArrayOutputStream()
        repeat(numSps) {
            val len = readU16(data, pos); pos += 2
            out.write(START_CODE); out.write(data, pos, len); pos += len
        }
        if (pos >= end) throw Mp4Exception("avcC 缺少 PPS 计数")
        val numPps = data[pos].toInt() and 0xFF; pos += 1
        repeat(numPps) {
            val len = readU16(data, pos); pos += 2
            out.write(START_CODE); out.write(data, pos, len); pos += len
        }
        return out.toByteArray()
    }

    /** hvcC → Annex-B（VPS/SPS/PPS）。 */
    private fun hvcCToAnnexB(data: ByteArray, box: Box): ByteArray {
        var pos = box.bodyStart
        val end = box.end
        if (pos + 23 > end) throw Mp4Exception("hvcC 过短")
        val numArrays = data[pos + 22].toInt() and 0xFF
        pos += 23
        val out = java.io.ByteArrayOutputStream()
        repeat(numArrays) {
            if (pos + 3 > end) throw Mp4Exception("hvcC 数组截断")
            pos++ // completeness + NAL unit type
            val numNalus = readU16(data, pos); pos += 2
            repeat(numNalus) {
                val len = readU16(data, pos); pos += 2
                out.write(START_CODE); out.write(data, pos, len); pos += len
            }
        }
        return out.toByteArray()
    }

    /**
     * AVCC/HVCC 样本（长度前缀分隔的 NALU）→ Annex-B（起始码分隔）。
     *
     * mp4 mdat 中 H264/H265 样本是 `[len|nalu]…`（len 为 [nalLengthSize] 字节大端），
     * 解码器与 Annex-B 形态的 csd 配套时要求样本同样为起始码分隔（Media3 Mp4Extractor
     * 即输出此形态）。remux 入库时调用本函数转换，容器内视频样本统一为 Annex-B。
     */
    fun avccSampleToAnnexB(payload: ByteArray, nalLengthSize: Int): ByteArray {
        require(nalLengthSize in 1..4) { "nalLengthSize 非法: $nalLengthSize" }
        val out = java.io.ByteArrayOutputStream(payload.size + 8)
        var pos = 0
        while (pos < payload.size) {
            if (pos + nalLengthSize > payload.size) throw Mp4Exception("样本尾部截断的 NALU 长度前缀")
            var len = 0
            for (i in 0 until nalLengthSize) len = (len shl 8) or (payload[pos + i].toInt() and 0xFF)
            pos += nalLengthSize
            if (len <= 0 || pos + len > payload.size) throw Mp4Exception("NALU 长度非法: $len")
            out.write(START_CODE)
            out.write(payload, pos, len)
            pos += len
        }
        return out.toByteArray()
    }

    /**
     * esds → DecoderSpecificInfo（AudioSpecificConfig）。
     * 结构：ES_Descriptor(0x03){ ES_ID, flags, [DecoderConfigDescriptor(0x04){ …, DSI(0x05) }] }
     */
    private fun esdsToAudioSpecificConfig(data: ByteArray, box: Box): ByteArray {
        val end = box.end
        var pos = box.bodyStart + 4 // version/flags
        if (pos >= end || data[pos].toInt() and 0xFF != 0x03) return ByteArray(0)
        pos++ // 指向 ES_Descriptor 变长长度字段
        val esLen = readDescLen(data, pos)
        pos += lenBytes(data, pos)
        val esEnd = (pos + esLen).coerceAtMost(end)
        return parseEsdsContent(data, pos, esEnd)
    }

    private fun parseEsdsContent(data: ByteArray, pos0: Int, esEnd: Int): ByteArray {
        var pos = pos0
        if (pos + 3 > esEnd) return ByteArray(0)
        val esId = readU16(data, pos); pos += 2
        val flags = data[pos].toInt() and 0xFF; pos += 1
        if (flags and 0x80 != 0) pos += 2 // streamDependenceFlag → dependsOn ES_ID
        if (flags and 0x40 != 0) { val l = data[pos].toInt() and 0xFF; pos += 1 + l } // URL_Flag
        if (flags and 0x20 != 0) pos += 2 // OCR_ES_Id
        // DecoderConfigDescriptor(0x04)
        if (pos < esEnd && data[pos].toInt() and 0xFF == 0x04) {
            pos++
            pos += lenBytes(data, pos)
            pos += 13 // objectTypeIndication(1) streamType(1) bufferSizeDB(3) maxBitrate(4) avgBitrate(4)
        }
        // DecoderSpecificInfo(0x05)
        if (pos < esEnd && data[pos].toInt() and 0xFF == 0x05) {
            pos++
            val lenPos = pos
            val len = readDescLen(data, pos)
            pos += lenBytes(data, lenPos)
            return data.copyOfRange(pos, (pos + len).coerceAtMost(esEnd))
        }
        return ByteArray(0)
    }


    /** 变长描述符长度（每字节低 7 位，最高位为续位）。 */
    private fun readDescLen(data: ByteArray, at: Int): Int {
        var pos = at
        var len = 0
        repeat(4) {
            val b = data[pos].toInt() and 0xFF
            pos++
            len = (len shl 7) or (b and 0x7F)
            if (b and 0x80 == 0) return len
        }
        return len
    }

    private fun lenBytes(data: ByteArray, at: Int): Int {
        var pos = at
        repeat(4) {
            if (data[pos].toInt() and 0x80 == 0) return pos - at + 1
            pos++
        }
        return 4
    }

    private val START_CODE = byteArrayOf(0, 0, 0, 1)
}
