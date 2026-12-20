package dev.eav.core.format

import dev.eav.core.EavConstants
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.crypto.Hpke
import java.nio.ByteBuffer
import java.nio.ByteOrder.BIG_ENDIAN

/** 编解码类型（按容器内 id 区分；与 MIME 无关，MIME 信息在服务端元数据里）。 */
enum class Codec(val id: Int) {
    H264(0),
    H265(1),
    AAC(2),
    OTHER(255);

    companion object {
        fun fromId(id: Int): Codec = entries.firstOrNull { it.id == id } ?: OTHER
    }
}

/**
 * 轨道元数据。csd（codec-specific data）：
 * - H264/H265：Annex-B 起始码分隔的 SPS/PPS（可直接做 MediaFormat csd-0）
 * - AAC：AudioSpecificConfig 原始字节
 */
class TrackMeta(
    val trackId: Int,
    val codec: Codec,
    val timescale: Int,
    val durationTs: Long,
    val width: Int = 0,
    val height: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val csd: ByteArray = ByteArray(0),
)

/** chunk 表项：offset 为密文在文件中的绝对偏移，startUs 为该块最小展示时间（微秒）。 */
class ChunkEntry(
    val offset: Long,
    val size: Int,
    val startUs: Long,
)

/**
 * EAV 明文头（不含 chunk 数据）。
 * [headerSize] 由 writer/reader 填充，其余字段由调用方给出。
 */
class EavHeader(
    val flags: Int,
    val fileUuid: ByteArray,
    val chunkSalt: Int,
    val totalDurationUs: Long,
    val tracks: List<TrackMeta>,
    val chunks: List<ChunkEntry>,
    val headerSize: Int = 0,
) {
    val isBlob: Boolean get() = flags and EavConstants.FLAG_BLOB != 0
}

class EavFormatException(message: String) : Exception(message)

/** 只含前 48 字节信息的轻量头（流式场景先解析出 headerSize 再拉全量）。 */
data class HeaderPrefix(
    val version: Int,
    val flags: Int,
    val fileUuid: ByteArray,
    val headerSize: Int,
    val chunkCount: Int,
    val chunkSalt: Int,
    val trackCount: Int,
    val totalDurationUs: Long,
)

// ----------------------------------------------------------------------
// 写
// ----------------------------------------------------------------------

object EavWriter {

    /**
     * 构建完整明文头：前缀(48) + track 记录 + chunk 表 + HMAC(32)。
     * MAC = HMAC-SHA256(Kh, bytes[0, headerSize-32))，Kh 由 contentKey 派生。
     */
    fun buildHeader(header: EavHeader, contentKey: ByteArray): ByteArray {
        require(header.fileUuid.size == 16) { "file uuid must be 16 bytes" }
        val trackBytes = header.tracks.map { serializeTrack(it) }
        val tracksSize = trackBytes.sumOf { it.size }
        val tableSize = header.chunks.size * EavConstants.CHUNK_ENTRY_SIZE
        val headerSize = EavConstants.PREFIX_SIZE + tracksSize + tableSize + EavConstants.MAC_SIZE

        val buf = ByteBuffer.allocate(headerSize).order(BIG_ENDIAN)
        // ---- 固定前缀 ----
        buf.put(EavConstants.MAGIC)
        buf.put(EavConstants.VERSION.toByte())
        buf.put(header.flags.toByte())
        buf.putShort(0) // reserved
        buf.put(header.fileUuid)
        buf.putInt(headerSize)
        buf.putInt(header.chunks.size)
        buf.putInt(header.chunkSalt)
        buf.putShort(header.tracks.size.toShort())
        buf.putShort(0) // reserved
        buf.putLong(header.totalDurationUs)
        // ---- track 记录 ----
        trackBytes.forEach { buf.put(it) }
        // ---- chunk 表 ----
        for (c in header.chunks) {
            buf.putLong(c.offset)
            buf.putInt(c.size)
            buf.putLong(c.startUs)
        }
        // ---- MAC ----
        val bodyLen = buf.position()
        val mac = Hpke.hmacSha256(
            EavConstants.headerMacKey(contentKey, header.fileUuid),
            buf.array().copyOfRange(0, bodyLen),
        )
        buf.put(mac)
        check(buf.position() == headerSize)
        return buf.array()
    }

    private fun serializeTrack(t: TrackMeta): ByteArray {
        val size = EavConstants.TRACK_RECORD_FIXED + 4 + t.csd.size
        val b = ByteBuffer.allocate(size).order(BIG_ENDIAN)
        b.put(t.trackId.toByte())
        b.put(t.codec.id.toByte())
        b.putShort(0) // reserved
        b.putInt(t.timescale)
        b.putLong(t.durationTs)
        b.putShort(t.width.toShort())
        b.putShort(t.height.toShort())
        b.putShort(t.sampleRate.toShort())
        b.putShort(t.channels.toShort())
        b.putInt(0) // reserved
        b.putInt(t.csd.size)
        b.put(t.csd)
        check(b.position() == size)
        return b.array()
    }
}

// ----------------------------------------------------------------------
// 读
// ----------------------------------------------------------------------

object EavReader {

    /** 解析前 [EavConstants.PREFIX_SIZE] 字节（不校验 MAC）。 */
    fun parsePrefix(head: ByteArray): HeaderPrefix {
        if (head.size < EavConstants.PREFIX_SIZE) throw EavFormatException("header too short: ${head.size}")
        val b = ByteBuffer.wrap(head, 0, EavConstants.PREFIX_SIZE).order(BIG_ENDIAN)
        val magic = ByteArray(4)
        b.get(magic)
        if (!magic.contentEquals(EavConstants.MAGIC)) throw EavFormatException("bad magic")
        val version = b.get().toInt() and 0xff
        if (version != EavConstants.VERSION) throw EavFormatException("unsupported version $version")
        val flags = b.get().toInt() and 0xff
        b.getShort() // reserved
        val uuid = ByteArray(16)
        b.get(uuid)
        val headerSize = b.int
        val chunkCount = b.int
        val chunkSalt = b.int
        val trackCount = b.short.toInt() and 0xffff
        b.getShort() // reserved
        val totalDurationUs = b.long
        return HeaderPrefix(version, flags, uuid, headerSize, chunkCount, chunkSalt, trackCount, totalDurationUs)
    }

    /**
     * 解析完整头（不校验 MAC —— Extractor 路径没有密钥；持有 contentKey 的调用方
     * 应使用 [parseAndVerify]，DataSource 层在打开文件时完成完整性校验）。
     * @param headerBytes 至少 headerSize 字节。
     */
    fun parse(headerBytes: ByteArray): EavHeader {
        val prefix = parsePrefix(headerBytes)
        if (headerBytes.size < prefix.headerSize) {
            throw EavFormatException("header truncated: need ${prefix.headerSize}, got ${headerBytes.size}")
        }
        val macStart = prefix.headerSize - EavConstants.MAC_SIZE

        val b = ByteBuffer.wrap(headerBytes, EavConstants.PREFIX_SIZE, macStart - EavConstants.PREFIX_SIZE).order(BIG_ENDIAN)
        val tracks = ArrayList<TrackMeta>(prefix.trackCount)
        repeat(prefix.trackCount) {
            val trackId = b.get().toInt() and 0xff
            val codec = Codec.fromId(b.get().toInt() and 0xff)
            b.getShort() // reserved
            val timescale = b.int
            val durationTs = b.long
            val width = b.short.toInt() and 0xffff
            val height = b.short.toInt() and 0xffff
            val sampleRate = b.short.toInt() and 0xffff
            val channels = b.short.toInt() and 0xffff
            b.getInt() // reserved
            val csdLen = b.int
            if (csdLen < 0 || csdLen > b.remaining()) throw EavFormatException("bad csd length $csdLen")
            val csd = ByteArray(csdLen)
            b.get(csd)
            tracks += TrackMeta(trackId, codec, timescale, durationTs, width, height, sampleRate, channels, csd)
        }
        val chunks = ArrayList<ChunkEntry>(prefix.chunkCount)
        repeat(prefix.chunkCount) {
            val offset = b.long
            val size = b.int
            val startUs = b.long
            if (size < 16) throw EavFormatException("chunk size < GCM tag: $size")
            chunks += ChunkEntry(offset, size, startUs)
        }
        return EavHeader(prefix.flags, prefix.fileUuid, prefix.chunkSalt, prefix.totalDurationUs, tracks, chunks, prefix.headerSize)
    }

    /**
     * 解析完整头并用 contentKey 校验 MAC（防篡改）。
     * @param headerBytes 至少 headerSize 字节；通常由 parsePrefix 先取 headerSize。
     */
    fun parseAndVerify(headerBytes: ByteArray, contentKey: ByteArray): EavHeader {
        val prefix = parsePrefix(headerBytes)
        if (headerBytes.size < prefix.headerSize) {
            throw EavFormatException("header truncated: need ${prefix.headerSize}, got ${headerBytes.size}")
        }
        val macStart = prefix.headerSize - EavConstants.MAC_SIZE
        val expected = Hpke.hmacSha256(
            EavConstants.headerMacKey(contentKey, prefix.fileUuid),
            headerBytes.copyOfRange(0, macStart),
        )
        val actual = headerBytes.copyOfRange(macStart, prefix.headerSize)
        if (!expected.contentEquals(actual)) throw EavFormatException("header MAC mismatch (tampered?)")
        return parse(headerBytes)
    }

    /** 整文件模式：解密全部 chunk（缓存回放、测试）。chunk 偏移按 Int 索引，文件上限 2GiB。 */
    fun decryptAll(header: EavHeader, contentKey: ByteArray, fileBytes: ByteArray): List<ByteArray> {
        val cipher = ChunkCipher(contentKey, header.fileUuid, header.chunkSalt)
        return header.chunks.mapIndexed { index, entry ->
            val from = entry.offset.toInt()
            val to = from + entry.size
            if (to > fileBytes.size) throw EavFormatException("chunk $index out of range")
            cipher.open(index, fileBytes.copyOfRange(from, to))
        }
    }
}

// ----------------------------------------------------------------------
// sample 分帧（chunk 明文内的样本序列）
// ----------------------------------------------------------------------

data class Sample(
    val trackId: Int,
    val keyframe: Boolean,
    val ptsUs: Long,
    val payload: ByteArray,
)

object SampleFraming {
    const val KEYFRAME_FLAG = 1
    private const val HEADER_SIZE = 14 // trackId(1) + flags(1) + ptsUs(8) + length(4)

    /** 单个样本 = trackId(1) || flags(1) || ptsUs(8, 有符号大端) || length(4, 大端) || payload */
    fun write(trackId: Int, keyframe: Boolean, ptsUs: Long, payload: ByteArray): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = trackId.toByte()
        out[1] = (if (keyframe) KEYFRAME_FLAG else 0).toByte()
        var t = ptsUs
        for (i in 9 downTo 2) {
            out[i] = (t and 0xff).toByte()
            t = t ushr 8
        }
        var len = payload.size
        for (i in 13 downTo 10) {
            out[i] = (len and 0xff).toByte()
            len = len ushr 8
        }
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /** 顺序读取 chunk 明文中的样本。 */
    class Reader(private val data: ByteArray) {
        private var pos = 0

        fun hasNext(): Boolean = pos < data.size

        fun next(): Sample {
            if (pos + HEADER_SIZE > data.size) throw EavFormatException("truncated sample framing at $pos")
            val trackId = data[pos].toInt() and 0xff
            val flags = data[pos + 1].toInt() and 0xff
            var ptsUs = 0L
            for (i in 0 until 8) ptsUs = (ptsUs shl 8) or (data[pos + 2 + i].toLong() and 0xff)
            var len = 0
            for (i in 0 until 4) len = (len shl 8) or (data[pos + 10 + i].toInt() and 0xff)
            pos += HEADER_SIZE
            if (len < 0 || pos + len > data.size) throw EavFormatException("bad sample length $len at $pos")
            val payload = data.copyOfRange(pos, pos + len)
            pos += len
            return Sample(trackId, flags and KEYFRAME_FLAG != 0, ptsUs, payload)
        }
    }
}

// ----------------------------------------------------------------------
// 整体负载（图片/音频）封装
// ----------------------------------------------------------------------

object EavBlob {

    /**
     * 把任意整体负载（图片、整段音频原始字节）封装为单 chunk 的完整 EAV 文件。
     * chunk0 密文长度 = 明文长度 + 16（GCM tag）。
     */
    fun encrypt(
        contentKey: ByteArray,
        fileUuid: ByteArray,
        chunkSalt: Int,
        flags: Int,
        payload: ByteArray,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(payload.size + 4096)
        encryptStream(contentKey, fileUuid, chunkSalt, flags, payload.size.toLong(), payload.inputStream(), out)
        return out.toByteArray()
    }

    /**
     * 流式封装：先写定长头（密文长度由 payloadSize 推出），再边读边加密写出。
     * 内存占用 O(缓冲区)，可处理 GB 级负载；输入字节数必须与 [payloadSize] 精确一致。
     */
    fun encryptStream(
        contentKey: ByteArray,
        fileUuid: ByteArray,
        chunkSalt: Int,
        flags: Int,
        payloadSize: Long,
        input: java.io.InputStream,
        output: java.io.OutputStream,
    ) {
        require(payloadSize >= 0) { "payloadSize must be >= 0" }
        // chunk 表 size 字段为 u32，Kotlin 侧用 Int 存储 → blob 负载上限 2GiB-16（图片/音频远够；
        // 视频走 M1c 的按 GOP 多 chunk 切分，单块不接近此上限）
        require(payloadSize <= Int.MAX_VALUE - 16L) { "blob payload too large: $payloadSize" }
        val cipherEngine = ChunkCipher(contentKey, fileUuid, chunkSalt)
        val ciphertextSize = (payloadSize + 16).toInt() // AES-GCM tag
        // 头大小与 chunk 表项内容无关（表项定长），两次构建得到相同 headerSize
        val probe = EavWriter.buildHeader(
            EavHeader(flags, fileUuid, chunkSalt, 0, emptyList(), listOf(ChunkEntry(0, ciphertextSize, 0))),
            contentKey,
        )
        val header = EavWriter.buildHeader(
            EavHeader(flags, fileUuid, chunkSalt, 0, emptyList(), listOf(ChunkEntry(probe.size.toLong(), ciphertextSize, 0))),
            contentKey,
        )
        check(header.size == probe.size)
        output.write(header)

        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(contentKey, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, cipherEngine.nonce(0)),
        )
        cipher.updateAAD(cipherEngine.aad(0))

        val buffer = ByteArray(64 * 1024)
        var consumed = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            consumed += n
            if (consumed > payloadSize) throw EavFormatException("input exceeds declared size $payloadSize")
            val out = cipher.update(buffer, 0, n)
            if (out.isNotEmpty()) output.write(out)
        }
        if (consumed != payloadSize) {
            throw EavFormatException("input size $consumed != declared size $payloadSize")
        }
        output.write(cipher.doFinal()) // GCM tag 尾随
    }
}
