package dev.eav.player.player

import android.net.FakeUri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.text.SubtitleParser
import dev.eav.core.hexToBytes
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * 决定性对比：同一部影片，
 *  A) 标准 Mp4Extractor 解原 mp4
 *  B) 我们的 EavExtractor 解 .eav
 * 输出两者的 Format 与样本时间戳序列差异 —— 差异即为播放卡死的根因线索。
 */
class FormatDiffTest {

    private data class S(val trackId: Int, val ptsUs: Long, val size: Int, val key: Boolean)

    private class Cap : ExtractorOutput {
        val formats = mutableMapOf<Int, Format>()
        val samples = mutableListOf<S>()
        val sampleHeads = mutableMapOf<Int, MutableList<String>>()
        var seekMap: SeekMap? = null
        private fun recordHead(trackId: Int, buf: ByteArray) {
            val list = sampleHeads.getOrPut(trackId) { mutableListOf() }
            if (list.size < 3) list += buf.take(12).joinToString("") { b -> "%02x".format(b) }
        }
        override fun track(trackId: Int, trackType: Int): TrackOutput = object : TrackOutput {
            override fun format(format: Format) { formats[trackId] = format }
            override fun sampleData(data: androidx.media3.common.DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                var read = 0
                val buf = ByteArray(length)
                while (read < length) {
                    val n = data.read(buf, read, length - read)
                    if (n < 0) break
                    read += n
                }
                recordHead(trackId, buf)
                return read
            }
            override fun sampleData(data: androidx.media3.common.util.ParsableByteArray, length: Int, sampleDataPart: Int) {
                val buf = ByteArray(length)
                data.readBytes(buf, 0, length)
                recordHead(trackId, buf)
            }
            override fun sampleMetadata(timeUs: Long, sampleFlags: Int, dataSize: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                samples += S(trackId, timeUs, dataSize, sampleFlags and C.BUFFER_FLAG_KEY_FRAME != 0)
            }
        }
        override fun endTracks() = Unit
        override fun seekMap(map: SeekMap) { seekMap = map }
    }

    private fun drain(extractor: Extractor, input: androidx.media3.extractor.ExtractorInput, cap: Cap, maxSamples: Int) {
        val holder = PositionHolder()
        var guard = 0
        while (cap.samples.size < maxSamples && guard++ < 100000) {
            val r = extractor.read(input, holder)
            if (r == Extractor.RESULT_END_OF_INPUT) return
        }
    }

    @Test
    fun diffStandardMp4VsOurEav() {
        val mp4 = File("/tmp/eav-m1c/source.mp4")
        val eav = File("/tmp/eav-m1c/full.eav")
        assumeTrue("测试文件不存在", mp4.exists() && eav.exists())

        // ---- A. Mp4Extractor ----
        val capA = Cap()
        val extA = Mp4Extractor(SubtitleParser.Factory.UNSUPPORTED)
        extA.init(capA)
        val fileA = FileDataSource()
        val lenA = fileA.open(DataSpec(FakeUri(mp4.absolutePath)))
        val inA = DefaultExtractorInput(fileA, 0, lenA)
        drain(extA, inA, capA, 400)
        fileA.close()

        // ---- B. EavExtractor + EavDataSource ----
        val capB = Cap()
        val extB = EavExtractor()
        extB.init(capB)
        val key = File("/tmp/eav-m1c/full.eav.key").readText().trim().hexToBytes()
        val dsB = EavDataSource(eav, key)
        val lenB = dsB.open(DataSpec(FakeUri(eav.absolutePath)))
        val inB = DefaultExtractorInput(dsB, 0, lenB)
        drain(extB, inB, capB, 400)
        dsB.close()

        // ---- Format diff ----
        val report = StringBuilder()
        for (trackId in listOf(0, 1)) {
            val fa = capA.formats[trackId]
            val fb = capB.formats[trackId]
            report.append("=== track $trackId ===\n")
            if (fa == null || fb == null) { report.append("MISSING: mp4=$fa eav=$fb\n"); continue }
            if (fa.toString() == fb.toString()) report.append("Format IDENTICAL\n")
            else { report.append("mp4: $fa\neav: $fb\n") }
            // csd（initializationData）逐字节对比：解码器要求 csd 形态与样本字节格式一致
            report.append("  csd mp4 n=${fa.initializationData.size}: " +
                fa.initializationData.joinToString(" ") { b -> "len=${b.size} head=${b.take(16).joinToString("") { x -> "%02x".format(x) }}" } + "\n")
            report.append("  csd eav n=${fb.initializationData.size}: " +
                fb.initializationData.joinToString(" ") { b -> "len=${b.size} head=${b.take(16).joinToString("") { x -> "%02x".format(x) }}" } + "\n")
            report.append(
                "  EXTRA mp4: id=${fa.id} container=${fa.containerMimeType}" +
                    "bitrate=${fa.bitrate} lang=${fa.language} frameRate=${fa.frameRate} " +
                    "preroll=${fa.hasPrerollSamples} encDelay=${fa.encoderDelay} encPad=${fa.encoderPadding} " +
                    "color=${fa.colorInfo} label=${fa.label} rotation=${fa.rotationDegrees}\n",
            )
            report.append(
                "  EXTRA eav: id=${fb.id} container=${fb.containerMimeType}" +
                    "bitrate=${fb.bitrate} lang=${fb.language} frameRate=${fb.frameRate} " +
                    "preroll=${fb.hasPrerollSamples} encDelay=${fb.encoderDelay} encPad=${fb.encoderPadding} " +
                    "color=${fb.colorInfo} label=${fb.label} rotation=${fb.rotationDegrees}\n",
            )
        }
        // ---- 时间戳 diff（按轨）----
        for (trackId in listOf(0, 1)) {
            val sa = capA.samples.filter { it.trackId == trackId }.take(12)
            val sb = capB.samples.filter { it.trackId == trackId }.take(12)
            report.append("=== track $trackId timestamps (mp4 vs eav) ===\n")
            for (i in 0 until maxOf(sa.size, sb.size)) {
                val a = sa.getOrNull(i); val b = sb.getOrNull(i)
                val mark = if (a != null && b != null && a.ptsUs == b.ptsUs && a.size == b.size) " " else "*"
                report.append("$mark mp4=${a?.ptsUs}/${a?.size} eav=${b?.ptsUs}/${b?.size}\n")
            }
        }
        // ---- 样本字节头（AVCC 长度前缀 vs Annex-B 起始码）----
        for (trackId in listOf(0, 1)) {
            report.append("=== track $trackId sample heads (mp4 vs eav) ===\n")
            val ha = capA.sampleHeads[trackId] ?: emptyList()
            val hb = capB.sampleHeads[trackId] ?: emptyList()
            for (i in 0 until maxOf(ha.size, hb.size)) {
                report.append("  mp4=${ha.getOrNull(i)} eav=${hb.getOrNull(i)}\n")
            }
        }
        report.append("mp4 seekMap dur=${capA.seekMap?.getDurationUs()} eav seekMap dur=${capB.seekMap?.getDurationUs()}\n")
        println(report)
        assertTrue(capA.samples.isNotEmpty() && capB.samples.isNotEmpty(), "both should extract samples")

        // ---- 确定性断言（M2 根因修复的回归防线）----
        // 1. csd 结构与字节必须与 Mp4Extractor 一致（按 NALU 拆分的 csd-0/csd-1…）
        for (trackId in listOf(0, 1)) {
            val fa = assertNotNull(capA.formats[trackId])
            val fb = assertNotNull(capB.formats[trackId])
            assertEquals(fa.initializationData.size, fb.initializationData.size, "track $trackId csd 数量不一致")
            for (i in fa.initializationData.indices) {
                assertContentEquals(fa.initializationData[i], fb.initializationData[i], "track $trackId csd[$i] 不一致")
            }
        }
        // 2. 视频样本载荷必须是 Annex-B（起始码分隔），与 csd 形态一致
        for (trackId in listOf(0, 1)) {
            val fmt = capB.formats[trackId] ?: continue
            if (fmt.sampleMimeType != MimeTypes.VIDEO_H264 && fmt.sampleMimeType != MimeTypes.VIDEO_H265) continue
            for (h in capB.sampleHeads[trackId].orEmpty()) {
                assertTrue(h.startsWith("00000001") || h.startsWith("000001"), "eav track $trackId 样本应为 Annex-B: $h")
            }
        }
    }
}
