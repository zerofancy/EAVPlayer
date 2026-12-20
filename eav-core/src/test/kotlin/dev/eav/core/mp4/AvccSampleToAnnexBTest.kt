package dev.eav.core.mp4

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

/**
 * AVCC（长度前缀）样本 → Annex-B（起始码分隔）转换单测。
 * 容器入库要求视频样本统一为 Annex-B（与 csd 形态一致），转换错误会直接卡死解码器。
 */
class AvccSampleToAnnexBTest {

    private fun len4(n: Int): ByteArray = byteArrayOf(
        (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte(),
    )

    private fun len2(n: Int): ByteArray = byteArrayOf((n ushr 8).toByte(), n.toByte())

    private fun sc(nalu: ByteArray): ByteArray = byteArrayOf(0, 0, 0, 1) + nalu

    @Test
    fun converts4ByteLengthPrefixes() {
        val n1 = byteArrayOf(0x65, 0x11, 0x22)
        val n2 = byteArrayOf(0x41, 0x33)
        val avcc = len4(n1.size) + n1 + len4(n2.size) + n2
        assertContentEquals(sc(n1) + sc(n2), Mp4Parser.avccSampleToAnnexB(avcc, 4))
    }

    @Test
    fun converts2ByteLengthPrefixes() {
        val n1 = byteArrayOf(0x67, 0x42, 0x00)
        val avcc = len2(n1.size) + n1
        assertContentEquals(sc(n1), Mp4Parser.avccSampleToAnnexB(avcc, 2))
    }

    @Test
    fun convertsSingleNalu() {
        val n1 = byteArrayOf(0x09, 0xf0.toByte())
        assertContentEquals(sc(n1), Mp4Parser.avccSampleToAnnexB(len4(2) + n1, 4))
    }

    @Test
    fun rejectsTruncatedLengthPrefix() {
        assertFailsWith<Mp4Exception> { Mp4Parser.avccSampleToAnnexB(byteArrayOf(0, 0, 0), 4) }
    }

    @Test
    fun rejectsLengthBeyondPayload() {
        // 声称 8 字节 NALU 但只有 2 字节
        assertFailsWith<Mp4Exception> { Mp4Parser.avccSampleToAnnexB(len4(8) + byteArrayOf(1, 2), 4) }
    }

    @Test
    fun rejectsZeroLengthNalu() {
        assertFailsWith<Mp4Exception> { Mp4Parser.avccSampleToAnnexB(len4(0) + byteArrayOf(1, 2), 4) }
    }

    @Test
    fun rejectsInvalidNalLengthSize() {
        assertFailsWith<IllegalArgumentException> { Mp4Parser.avccSampleToAnnexB(byteArrayOf(1), 0) }
        assertFailsWith<IllegalArgumentException> { Mp4Parser.avccSampleToAnnexB(byteArrayOf(1), 5) }
    }
}
