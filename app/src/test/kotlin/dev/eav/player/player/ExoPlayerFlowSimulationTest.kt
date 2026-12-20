package dev.eav.player.player

import android.net.FakeUri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.PositionHolder
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.format.EavReader
import dev.eav.core.format.SampleFraming
import dev.eav.core.hexToBytes
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * 模拟 ExoPlayer 生产输入层（DefaultExtractorInput + open/seek 重开流程），
 * 在真实 .eav 文件上跑 EavExtractor，离线复现/排除播放器交互问题。
 */
class ExoPlayerFlowSimulationTest {

    private val eav = File("/tmp/eav-m1c/full.eav")
    private val keyFile = File("/tmp/eav-m1c/full.eav.key")

    private data class Sample(val trackId: Int, val keyframe: Boolean, val ptsUs: Long, val size: Int)

    /** 独立解前 N 块并按分帧还原样本列表（不经过 DataSource/Extractor）。 */
    private fun independentSamples(contentKey: ByteArray, chunkCount: Int): Pair<ByteArray, List<Sample>> {
        val headerBytes: ByteArray
        val samples = mutableListOf<Sample>()
        RandomAccessFile(eav, "r").use { raf ->
            val prefix = ByteArray(48)
            raf.readFully(prefix)
            val p = EavReader.parsePrefix(prefix)
            headerBytes = ByteArray(p.headerSize).also { raf.seek(0); raf.readFully(it) }
            val header = EavReader.parseAndVerify(headerBytes, contentKey)
            val cipher = ChunkCipher(contentKey, header.fileUuid, header.chunkSalt)
            for (i in 0 until chunkCount) {
                val e = header.chunks[i]
                val ct = ByteArray(e.size).also { raf.seek(e.offset); raf.readFully(it) }
                val reader = SampleFraming.Reader(cipher.open(i, ct))
                while (reader.hasNext()) {
                    val s = reader.next()
                    samples += Sample(s.trackId, s.keyframe, s.ptsUs, s.payload.size)
                }
            }
        }
        return headerBytes to samples
    }

    private class CollectingOutput : androidx.media3.extractor.ExtractorOutput {
        val got = mutableListOf<Sample>()
        var ended = false
        var seekMap: androidx.media3.extractor.SeekMap? = null
        private val pending = HashMap<Int, android.util.Pair<Long, Int>>()

        override fun track(trackId: Int, trackType: Int): androidx.media3.extractor.TrackOutput =
            object : androidx.media3.extractor.TrackOutput {
                override fun format(format: androidx.media3.common.Format) = Unit
                override fun sampleData(
                    data: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int,
                ): Int = throw UnsupportedOperationException()
                override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) = Unit
                override fun sampleMetadata(
                    timeUs: Long, sampleFlags: Int, dataSize: Int, offset: Int,
                    cryptoData: androidx.media3.extractor.TrackOutput.CryptoData?,
                ) {
                    got += Sample(trackId, sampleFlags and C.BUFFER_FLAG_KEY_FRAME != 0, timeUs, dataSize)
                }
            }

        override fun endTracks() { ended = true }
        override fun seekMap(map: androidx.media3.extractor.SeekMap) { seekMap = map }
    }

    @Test
    fun extractorThroughDefaultExtractorInputMatchesIndependent() {
        assumeTrue("测试文件不存在，跳过", eav.exists() && keyFile.exists())
        val contentKey = keyFile.readText().trim().hexToBytes()
        val (headerBytes, want) = independentSamples(contentKey, chunkCount = 2)
        val headerSize = headerBytes.size

        val extractor = EavExtractor()
        val output = CollectingOutput()
        extractor.init(output)

        // ---- 阶段1：初始加载（position=0）----
        val ds = EavDataSource(eav, contentKey)
        try {
            var length = ds.open(DataSpec(FakeUri(), 0L, C.LENGTH_UNSET.toLong()))
            var input = DefaultExtractorInput(ds, 0L, length)
            val holder = PositionHolder()

            var result = extractor.read(input, holder)
            assertTrue(output.ended, "读头后应 endTracks")
            val seekMap = output.seekMap!!
            assertEquals(headerSize.toLong(), seekMap.getSeekPoints(0L).first.position)

            // 模拟 ExoPlayer：准备完成后 seekTo(0) → 取消初始加载 → 从块0重开
            val reopenPos = seekMap.getSeekPoints(0L).first.position
            assertEquals(headerSize.toLong(), reopenPos)
            ds.close()
            length = ds.open(DataSpec(FakeUri(), reopenPos, C.LENGTH_UNSET.toLong()))
            extractor.seek(reopenPos, 0L)
            input = DefaultExtractorInput(ds, reopenPos, length)

            // ---- 阶段2：读完前两块的全部样本 ----
            val guard = System.currentTimeMillis() + 30_000
            while (output.got.size < want.size) {
                result = extractor.read(input, holder)
                if (result == androidx.media3.extractor.Extractor.RESULT_END_OF_INPUT) break
                assertTrue(
                    result == androidx.media3.extractor.Extractor.RESULT_CONTINUE,
                    "unexpected result $result at sample=${output.got.size}",
                )
                if (System.currentTimeMillis() > guard) break
            }

            // ---- 比对（public id: audio=0/video=1；EAV id: video=0/audio=1 → 互换）----
            assertTrue(output.got.size >= want.size, "只读出 ${output.got.size} / ${want.size} 样本")
            want.forEachIndexed { i, w ->
                val g = output.got[i]
                val publicId = if (w.trackId == 0) 1 else 0
                assertEquals(publicId, g.trackId, "sample $i publicTrackId")
                assertEquals(w.ptsUs, g.ptsUs, "sample $i ptsUs")
                assertEquals(w.keyframe, g.keyframe, "sample $i keyframe")
                assertEquals(w.size, g.size, "sample $i size")
            }
        } finally {
            ds.close()
        }
    }
}
