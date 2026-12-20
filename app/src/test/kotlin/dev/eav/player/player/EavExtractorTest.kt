package dev.eav.player.player

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.test.utils.FakeExtractorInput
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.Test

/** EavExtractor：明文头解析 → 轨道 Format → 逐样本输出 → seek 语义。 */
class EavExtractorTest {

    private class CapturingTrackOutput(val trackId: Int) : TrackOutput {
        var format: Format? = null
        data class S(val ptsUs: Long, val flags: Int, val payload: ByteArray)
        val samples = mutableListOf<S>()
        private var pending = ByteArray(0)

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(data: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int =
            throw UnsupportedOperationException("测试不走 DataReader 路径")

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            pending = ByteArray(length)
            data.data.copyInto(pending, 0, data.position, data.position + length)
        }

        override fun sampleMetadata(
            timeUs: Long,
            sampleFlags: Int,
            dataSize: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) {
            assertEquals(dataSize, pending.size)
            samples += S(timeUs, sampleFlags, pending)
            pending = ByteArray(0)
        }
    }

    private class CapturingOutput : ExtractorOutput {
        val tracks = mutableMapOf<Int, CapturingTrackOutput>()
        var seekMap: SeekMap? = null
            private set
        var ended = false
            private set

        override fun track(trackId: Int, trackType: Int): TrackOutput =
            CapturingTrackOutput(trackId).also { tracks[trackId] = it }

        override fun endTracks() {
            ended = true
        }

        override fun seekMap(map: SeekMap) {
            seekMap = map
        }
    }

    private fun inputFrom(bytes: ByteArray, offset: Int = 0): FakeExtractorInput =
        FakeExtractorInput.Builder().setData(bytes.copyOfRange(offset, bytes.size)).build()

    private fun readToEnd(extractor: EavExtractor, input: FakeExtractorInput) {
        val holder = PositionHolder()
        var guard = 0
        while (true) {
            val r = extractor.read(input, holder)
            if (r == Extractor.RESULT_END_OF_INPUT) return
            assertTrue(r == Extractor.RESULT_CONTINUE || r == Extractor.RESULT_SEEK, "unexpected result $r")
            if (++guard > 1000) throw AssertionError("too many reads without EOF")
        }
    }

    private fun newExtractor(built: BuiltEav): Pair<EavExtractor, CapturingOutput> {
        val extractor = EavExtractor()
        val output = CapturingOutput()
        extractor.init(output)
        return extractor to output
    }

    @Test
    fun headerEmitsFormatsAndSamplesInOrder() {
        val built = TestEavBuilder.build()
        val (extractor, output) = newExtractor(built)
        val input = inputFrom(built.logical)

        assertTrue(extractor.sniff(input), "sniff 应识别 EAV magic")
        val holder = PositionHolder()
        assertEquals(Extractor.RESULT_CONTINUE, extractor.read(input, holder)) // 读头

        assertTrue(output.ended)
        val seekMap = assertNotNull(output.seekMap)
        assertTrue(seekMap.isSeekable)
        assertEquals(900_000L, seekMap.getDurationUs())

        // 轨道格式（track 输出 id 与 Mp4Extractor 对齐：audio=0, video=1）
        val audio = assertNotNull(output.tracks[0])
        val video = assertNotNull(output.tracks[1])
        val vf = assertNotNull(video.format)
        assertEquals(MimeTypes.VIDEO_H264, vf.sampleMimeType)
        assertEquals(640, vf.width)
        assertEquals(360, vf.height)
        // csd 按 NALU 拆分为 csd-0/csd-1（与 Mp4Extractor 输出结构一致）
        assertEquals(2, vf.initializationData.size)
        assertContentEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e), vf.initializationData[0])
        assertContentEquals(byteArrayOf(0, 0, 0, 1, 0x68, 0xce.toByte()), vf.initializationData[1])
        val af = assertNotNull(audio.format)
        assertEquals(MimeTypes.AUDIO_AAC, af.sampleMimeType)
        assertEquals(48000, af.sampleRate)
        assertEquals(2, af.channelCount)

        // 逐样本：顺序、pts、关键帧标志、载荷字节（样本交错存储，按轨收集比对）
        readToEnd(extractor, input)
        val expected = built.samples
        val vSamples = video.samples
        val aSamples = audio.samples
        val expV = expected.filter { it.trackId == 0 }
        val expA = expected.filter { it.trackId == 1 }
        assertEquals(expV.size, vSamples.size)
        assertEquals(expA.size, aSamples.size)
        expV.forEachIndexed { i, e ->
            assertEquals(e.ptsUs, vSamples[i].ptsUs)
            assertEquals(e.keyframe, (vSamples[i].flags and C.BUFFER_FLAG_KEY_FRAME) != 0)
            assertContentEquals(e.payload, vSamples[i].payload)
        }
        expA.forEachIndexed { i, e ->
            assertEquals(e.ptsUs, aSamples[i].ptsUs)
            assertContentEquals(e.payload, aSamples[i].payload)
        }
        // 关键帧标志语义：视频只有 keyframe 样本带 KEY_FRAME
        assertTrue((vSamples[0].flags and C.BUFFER_FLAG_KEY_FRAME) != 0)
        assertTrue((vSamples[1].flags and C.BUFFER_FLAG_KEY_FRAME) == 0)
    }

    @Test
    fun seekMapMapsTimeToChunkStart() {
        val built = TestEavBuilder.build()
        val (extractor, output) = newExtractor(built)
        val input = inputFrom(built.logical)
        extractor.read(input, PositionHolder()) // 先读头

        val seekMap = assertNotNull(output.seekMap)
        val headerSize = built.header.headerSize
        // 早于首块 → 块0（逻辑偏移 = headerSize）
        assertEquals(headerSize.toLong(), seekMap.getSeekPoints(0).first.position)
        // 40ms 与更晚时间 → chunk1
        val expectedChunk1 = (headerSize + built.chunkPlaintexts[0].size).toLong()
        assertEquals(expectedChunk1, seekMap.getSeekPoints(40_000).first.position)
        assertEquals(expectedChunk1, seekMap.getSeekPoints(899_999).first.position)
    }

    @Test
    fun seekContinuesFromTargetChunkWithoutRereadingHeader() {
        val built = TestEavBuilder.build()
        val (extractor, output) = newExtractor(built)
        val input = inputFrom(built.logical)
        extractor.read(input, PositionHolder()) // 读头
        readToEnd(extractor, input)              // 读完全部样本

        // seek 到 chunk1（media3 契约：后续输入从 position 开始）
        val chunk1Pos = built.header.headerSize + built.chunkPlaintexts[0].size
        extractor.seek(chunk1Pos.toLong(), 40_000L)
        val input2 = inputFrom(built.logical, offset = chunk1Pos)
        readToEnd(extractor, input2)

        val video = assertNotNull(output.tracks[1])
        val audio = assertNotNull(output.tracks[0])
        // seek 前已读全（3 视频/2 音频）；seek 到 chunk1 后继续读 → 追加 chunk1 的 1 视频/1 音频
        assertEquals(built.samples.count { it.trackId == 0 } + 1, video.samples.size)
        assertEquals(built.samples.count { it.trackId == 1 } + 1, audio.samples.size)
        val lastVideo = video.samples.last()
        assertEquals(40_000L, lastVideo.ptsUs)
        assertTrue((lastVideo.flags and C.BUFFER_FLAG_KEY_FRAME) != 0, "seek 后首个视频样本应是关键帧")
        assertContentEquals(
            built.samples.filter { it.trackId == 0 }.map { it.ptsUs }.toLongArray() + 40_000L,
            video.samples.map { it.ptsUs }.toLongArray(),
        )
    }

    @Test
    fun sniffRejectsNonEavData() {
        val extractor = EavExtractor()
        extractor.init(CapturingOutput())
        val input = FakeExtractorInput.Builder().setData(byteArrayOf(0x49, 0x44, 0x33, 0x04, 0, 0, 0, 0)).build()
        kotlin.test.assertFalse(extractor.sniff(input))
    }
}
