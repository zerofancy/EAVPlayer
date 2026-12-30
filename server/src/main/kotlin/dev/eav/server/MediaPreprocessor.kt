package dev.eav.server

import dev.eav.core.format.CoverInput
import dev.eav.core.format.CoverMime
import dev.eav.core.format.EavPreviewPack
import dev.eav.core.format.PreviewFrameInput
import java.awt.Image
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 服务端媒体预处理（M4）：
 * - 视频默认封面抽帧（嵌入 `.eav`）
 * - 图片缩放封面生成（嵌入 `.eav`）
 * - 视频进度预览图按可拖动间隔批量抽帧并打包为独立加密 `EAVP` 文件
 *
 * 依赖本机 `ffmpeg`（若环境未安装 `ffmpeg`，视频封面/预览预处理优雅降级返回 null，不阻塞入库）。
 */
object MediaPreprocessor {

    private const val COVER_MAX_WIDTH = 480
    private const val PREVIEW_WIDTH = 160
    private const val MAX_PREVIEW_FRAMES = 240

    /** 从 MP4 抽取单帧作为默认封面（宽 480px JPEG）。 */
    fun extractVideoCover(mp4: File, durationMs: Long): CoverInput? {
        val durationSec = (durationMs / 1000.0).coerceAtLeast(0.0)
        val preferredSec = if (durationSec > 2.0) min(10.0, durationSec * 0.1) else 0.0
        val bytes = runFfmpegCover(mp4, preferredSec)
            ?: if (preferredSec > 0.0) runFfmpegCover(mp4, 0.0) else null
        return bytes?.takeIf { it.isNotEmpty() }?.let { CoverInput(it, CoverMime.JPEG) }
    }

    /** 将上传图片等比缩放为宽 <= 480px 的 JPEG 封面。 */
    fun generateImageCover(imageBytes: ByteArray): CoverInput? {
        val src = runCatching { ImageIO.read(imageBytes.inputStream()) }.getOrNull() ?: return null
        if (src.width <= 0 || src.height <= 0) return null
        val targetW = min(COVER_MAX_WIDTH, src.width)
        val targetH = max(1, (src.height.toDouble() * targetW / src.width).roundToInt())
        val scaled = src.getScaledInstance(targetW, targetH, Image.SCALE_SMOOTH)
        val rgb = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.drawImage(scaled, 0, 0, null)
        } finally {
            g.dispose()
        }
        val out = ByteArrayOutputStream()
        if (!ImageIO.write(rgb, "jpg", out)) return null
        val jpeg = out.toByteArray()
        return jpeg.takeIf { it.isNotEmpty() }?.let { CoverInput(it, CoverMime.JPEG) }
    }

    /**
     * 按视频时长自适应间隔抽帧，打包为 `EAVP` 并用 `contentKey` 派生密钥加密。
     * 返回加密后的 `.preview.eavp` 字节数组；若本机无 `ffmpeg` 或抽帧失败返回 null。
     */
    fun generateVideoPreviewPack(
        mp4: File,
        durationMs: Long,
        contentKey: ByteArray,
        fileUuid: ByteArray,
    ): ByteArray? {
        val durationSec = max(1.0, durationMs / 1000.0)
        val intervalSec = choosePreviewIntervalSec(durationSec)
        val tmpDir = Files.createTempDirectory("eav-preview-").toFile()
        return try {
            val outPattern = File(tmpDir, "frame_%05d.jpg").absolutePath
            val vf = "fps=1/$intervalSec,scale=$PREVIEW_WIDTH:-2"
            val proc = try {
                ProcessBuilder(
                    "ffmpeg",
                    "-v", "error",
                    "-i", mp4.absolutePath,
                    "-vf", vf,
                    "-q:v", "7",
                    "-y",
                    outPattern,
                )
                    .redirectErrorStream(true)
                    .start()
            } catch (_: Exception) {
                return null
            }
            val finished = proc.waitFor(120, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            if (proc.exitValue() != 0) return null

            val frameFiles = tmpDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") }
                ?.sortedBy { it.name }
                ?: return null
            if (frameFiles.isEmpty()) return null

            val firstImg = runCatching { ImageIO.read(frameFiles.first()) }.getOrNull()
            val width = firstImg?.width ?: PREVIEW_WIDTH
            val height = firstImg?.height ?: 90

            val inputs = frameFiles.mapIndexed { index, file ->
                val timeUs = index.toLong() * intervalSec.toLong() * 1_000_000L
                PreviewFrameInput(timeUs, file.readBytes())
            }
            val plain = EavPreviewPack.encode(width, height, inputs)
            EavPreviewPack.encrypt(contentKey, fileUuid, plain)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    internal fun choosePreviewIntervalSec(durationSec: Double): Int = when {
        durationSec <= 15.0 -> 1
        durationSec <= 300.0 -> 2
        durationSec <= 1200.0 -> 5
        else -> max(5, ceil(durationSec / MAX_PREVIEW_FRAMES).toInt())
    }

    private fun runFfmpegCover(mp4: File, seekSec: Double): ByteArray? {
        val proc = try {
            ProcessBuilder(
                "ffmpeg",
                "-v", "error",
                "-ss", String.format(java.util.Locale.US, "%.3f", seekSec),
                "-i", mp4.absolutePath,
                "-frames:v", "1",
                "-vf", "scale=$COVER_MAX_WIDTH:-2",
                "-q:v", "4",
                "-f", "image2pipe",
                "-vcodec", "mjpeg",
                "-",
            ).start()
        } catch (_: Exception) {
            return null
        }
        val stdout = proc.inputStream.readBytes()
        val finished = proc.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return null
        }
        return if (proc.exitValue() == 0 && stdout.isNotEmpty()) stdout else null
    }
}
