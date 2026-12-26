package dev.eav.core.format

import dev.eav.core.mp4.Mp4Document
import dev.eav.core.mp4.Mp4Parser
import dev.eav.core.mp4.Mp4Sample
import dev.eav.core.mp4.Mp4Track
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * M1c remux 测试：用 ffmpeg 现场生成双轨样例（GOP=12 强制多 chunk），
 * remux 后回读 EAV，与 MP4 解析结果逐样本比对（数量、载荷字节、关键帧位置、时长）。
 * 依赖本机 ffmpeg，缺失时整组跳过（assume）。
 */
class EavRemuxTest {

    private val random = SecureRandom()

    private fun ffmpegAvailable(): Boolean = try {
        ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().waitFor() == 0
    } catch (e: Exception) {
        false
    }

    private fun generateSample(dir: File): File {
        val out = File(dir, "sample.mp4")
        val pb = ProcessBuilder(
            "ffmpeg", "-y", "-loglevel", "error",
            "-f", "lavfi", "-i", "testsrc2=duration=6:size=320x240:rate=24",
            "-f", "lavfi", "-i", "sine=frequency=440:duration=6",
            "-c:v", "libx264", "-preset", "ultrafast",
            "-g", "12", "-keyint_min", "12", "-sc_threshold", "0",
            "-c:a", "aac", "-ar", "48000", "-ac", "2",
            "-shortest", out.absolutePath,
        )
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.readBytes().decodeToString()
        check(proc.waitFor() == 0) { "ffmpeg 生成样例失败: $output" }
        return out
    }

    @Test
    fun remuxRoundtripMatchesMp4Samples() {
        assumeTrue("ffmpeg 不可用，跳过", ffmpegAvailable())
        val dir = kotlin.io.path.createTempDirectory("eav-remux").toFile()
        try {
            val mp4 = generateSample(dir)
            val doc = Mp4Parser.parse(mp4)
            assertEquals(2, doc.tracks.size)
            val video = doc.video ?: error("缺少视频轨")
            val audio = doc.audio ?: error("缺少音频轨")

            // ---- ffmpeg 样例的已知参数 ----
            assertEquals(144, video.samples.size)            // 6s × 24fps
            assertEquals(320, video.width)
            assertEquals(240, video.height)
            assertTrue(audio.samples.size in 270..295)       // 6s AAC@48k/1024 ≈ 281±
            assertEquals(48000, audio.sampleRate)
            assertEquals(2, audio.channels)
            assertTrue(video.csd.size > 4 && video.csd[0].toInt() == 0 && video.csd[1].toInt() == 0) // Annex-B 起始码
            val videoKeyframes = video.samples.count { it.keyframe }
            assertTrue(videoKeyframes in 10..14, "GOP12/6s 应约 12 个关键帧，实际 $videoKeyframes")

            // ---- remux ----
            val contentKey = ByteArray(32).also { random.nextBytes(it) }
            val uuid = ByteArray(16).also { random.nextBytes(it) }
            val salt = random.nextInt()
            val eavBytes = ByteArrayOutputStream().also { out ->
                EavRemux.mux(mp4, contentKey, uuid, salt, out)
            }.toByteArray()

            // ---- 回读 EAV ----
            val header = EavReader.parseAndVerify(eavBytes, contentKey)
            assertEquals(2, header.tracks.size)
            val hVideo = header.tracks.first { it.trackId == 0 }
            val hAudio = header.tracks.first { it.trackId == 1 }
            assertEquals(Codec.H264, hVideo.codec)
            assertEquals(320, hVideo.width)
            assertEquals(240, hVideo.height)
            assertContentEqualsCompat(video.csd, hVideo.csd)
            assertEquals(Codec.AAC, hAudio.codec)
            assertEquals(48000, hAudio.sampleRate)
            assertEquals(2, hAudio.channels)

            // chunk 数 = 关键帧分组（首个关键帧不开新块）
            assertEquals(videoKeyframes, header.chunks.size)
            assertTrue(header.totalDurationUs in 5_900_000..6_100_000,
                "时长应约 6s，实际 ${header.totalDurationUs}us")

            // ---- 逐样本比对：解密后按轨还原，视频样本为原样本 AVCC→Annex-B 后的字节 ----
            // （容器内视频样本统一 Annex-B，与 csd 形态一致，解码器可直接消费）
            val decrypted = EavReader.decryptAll(header, contentKey, eavBytes)
            val perTrack = HashMap<Int, MutableList<Pair<Boolean, ByteArray>>>()
            for ((index, chunk) in decrypted.withIndex()) {
                val reader = SampleFraming.Reader(chunk)
                var first = true
                while (reader.hasNext()) {
                    val sample = reader.next()
                    // 分块 1..n 必须以视频关键帧样本起始
                    if (index > 0 && first) {
                        assertEquals(Mp4Document.VIDEO_TRACK, sample.trackId)
                        assertTrue(sample.keyframe, "chunk $index 首样本必须是视频关键帧")
                    }
                    first = false
                    perTrack.getOrPut(sample.trackId) { ArrayList() }.add(sample.keyframe to sample.payload)
                }
            }

            val outVideo = perTrack[Mp4Document.VIDEO_TRACK] ?: error("无视频样本")
            val outAudio = perTrack[Mp4Document.AUDIO_TRACK] ?: error("无音频样本")
            assertEquals(video.samples.size, outVideo.size)
            assertEquals(audio.samples.size, outAudio.size)
            // 载荷字节逐样本一致（存储序 = 每轨 stbl 序）；视频为 Annex-B 形态
            assertTrue(video.nalLengthSize in 1..4, "视频轨应有 AVCC 长度前缀宽度，实际 ${video.nalLengthSize}")
            video.samples.forEachIndexed { i, orig ->
                assertTrue(orig.keyframe == outVideo[i].first, "视频样本 $i 关键帧标志不一致")
                val expected = Mp4Parser.avccSampleToAnnexB(readSample(mp4, orig.offset, orig.size), video.nalLengthSize)
                assertContentEqualsCompat(expected, outVideo[i].second)
                val p = outVideo[i].second
                val annexB = (p.size >= 4 && p[0] == 0.toByte() && p[1] == 0.toByte() && p[2] == 0.toByte() && p[3] == 1.toByte()) ||
                    (p.size >= 3 && p[0] == 0.toByte() && p[1] == 0.toByte() && p[2] == 1.toByte())
                assertTrue(annexB, "视频样本 $i 应以 Annex-B 起始码开头")
            }
            audio.samples.forEachIndexed { i, orig ->
                assertContentEqualsCompat(
                    readSample(mp4, orig.offset, orig.size),
                    outAudio[i].second,
                )
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    /**
     * 回归防线：当源 MP4 的 mdat 音画严重非交错（例如全部音频集中写在文件最前部、视频全在后面）时，
     * remux 仍必须按视频 GOP 时间窗分配音频样本，确保每个 chunk 内的音画时间同步、任意 Seek 只拉单块。
     */
    @Test
    fun nonInterleavedMp4AlignsAudioToVideoGopWindows() {
        val dir = kotlin.io.path.createTempDirectory("eav-remux-non-interleaved").toFile()
        try {
            val rawFile = File(dir, "fake.mdat")
            val rawOut = ByteArrayOutputStream()
            // 构造：前部放全部 9 帧音频（0s..8s），后部放全部 6 帧视频（3 个 GOP，每 3s 一个 IDR）
            val audioSamples = ArrayList<Mp4Sample>()
            for (sec in 0 until 9) {
                val off = rawOut.size().toLong()
                val payload = ByteArray(16) { (sec + 1).toByte() }
                rawOut.write(payload)
                val ts = sec * 48_000L
                audioSamples += Mp4Sample(Mp4Document.AUDIO_TRACK, off, payload.size, ts, ts, true)
            }
            val videoSamples = ArrayList<Mp4Sample>()
            for (i in 0 until 6) {
                val off = rawOut.size().toLong()
                val nalu = ByteArray(20) { (0x40 + i).toByte() }
                // AVCC 4 字节长度前缀
                val avcc = byteArrayOf(0, 0, 0, nalu.size.toByte()) + nalu
                rawOut.write(avcc)
                val sec = i * 1500L // 0s, 1.5s, 3s(IDR), 4.5s, 6s(IDR), 7.5s
                val ts = sec * 90L
                videoSamples += Mp4Sample(Mp4Document.VIDEO_TRACK, off, avcc.size, ts, ts, i % 2 == 0)
            }
            rawFile.writeBytes(rawOut.toByteArray())

            val doc = Mp4Document(
                listOf(
                    Mp4Track(
                        trackId = Mp4Document.VIDEO_TRACK, handler = "vide", codec = Codec.H264,
                        timescale = 90_000, durationTs = 9 * 90_000L, width = 640, height = 360,
                        sampleRate = 0, channels = 0, csd = byteArrayOf(0, 0, 0, 1, 0x67, 0x42),
                        samples = videoSamples, nalLengthSize = 4,
                    ),
                    Mp4Track(
                        trackId = Mp4Document.AUDIO_TRACK, handler = "soun", codec = Codec.AAC,
                        timescale = 48_000, durationTs = 9 * 48_000L, width = 0, height = 0,
                        sampleRate = 48_000, channels = 2, csd = byteArrayOf(0x11, 0x90.toByte()),
                        samples = audioSamples, nalLengthSize = 0,
                    ),
                ),
            )

            val contentKey = ByteArray(32).also { random.nextBytes(it) }
            val uuid = ByteArray(16).also { random.nextBytes(it) }
            val eavBytes = ByteArrayOutputStream().also { out ->
                EavRemux.mux(doc, rawFile, contentKey, uuid, random.nextInt(), out)
            }.toByteArray()

            val header = EavReader.parseAndVerify(eavBytes, contentKey)
            assertEquals(3, header.chunks.size)
            assertEquals(listOf(0L, 3_000_000L, 6_000_000L), header.chunks.map { it.startUs })

            val decrypted = EavReader.decryptAll(header, contentKey, eavBytes)
            for (idx in 0 until 3) {
                val reader = SampleFraming.Reader(decrypted[idx])
                val videoPts = mutableListOf<Long>()
                val audioPts = mutableListOf<Long>()
                var first = true
                while (reader.hasNext()) {
                    val s = reader.next()
                    if (first) {
                        assertEquals(Mp4Document.VIDEO_TRACK, s.trackId)
                        assertTrue(s.keyframe)
                        first = false
                    }
                    if (s.trackId == Mp4Document.VIDEO_TRACK) videoPts += s.ptsUs else audioPts += s.ptsUs
                }
                val winStart = idx * 3_000_000L
                val winEnd = (idx + 1) * 3_000_000L
                assertEquals(2, videoPts.size, "chunk $idx 应有 2 帧视频")
                assertEquals(3, audioPts.size, "chunk $idx 应有 3 帧时间对齐的音频")
                assertTrue(audioPts.all { it in winStart until winEnd }, "chunk $idx 音频时间应在 [$winStart, $winEnd): $audioPts")
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun readSample(file: File, offset: Long, size: Int): ByteArray {
        val out = ByteArray(size)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(out)
        }
        return out
    }

    private fun assertContentEqualsCompat(expected: ByteArray, actual: ByteArray) {
        kotlin.test.assertContentEquals(expected, actual)
    }
}
