package dev.eav.player.player

import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import dev.eav.core.EavConstants

/**
 * EAV 自定义 Extractor（M2 实现，当前为结构占位，保证接口签名编译期对齐 Media3）。
 *
 * 设计（详见 docs/EAV-SPEC-v0.md §播放管线）：
 *   DataSource 负责按 chunk 拉密文并解密，向 Extractor 呈现一个“逻辑明文文件”：
 *     [明文头][chunk0 明文][chunk1 明文]…
 *   Extractor 只面对明文：
 *   1. sniff/read 解析头 → 构造各轨道 MediaFormat（csd 来自头里的 track 记录）
 *   2. 输出 SeekMap：用 chunk 表的 startUs 二分，seek 到目标时间 → 定位 chunk
 *   3. 逐 sample 输出（样本在 chunk 明文里按 [trackId|flags|len|payload] 分帧）
 */
class EavExtractor : Extractor {

    override fun sniff(input: ExtractorInput): Boolean = try {
        val magic = ByteArray(4)
        input.peekFully(magic, 0, magic.size)
        magic.contentEquals(EavConstants.MAGIC)
    } catch (e: Exception) {
        false
    }

    override fun init(output: ExtractorOutput) {
        TODO("M2: 解析明文头 → trackOutput.format(csd…) → output.endTracks() → output.seekMap(chunk 表)")
    }

    override fun seek(positionUs: Long, seekTimeUs: Long) {
        TODO("M2: 按 startUs 二分定位目标 chunk")
    }

    override fun read(input: ExtractorInput, positionHolder: PositionHolder): Int {
        TODO("M2: 读样本分帧 → 输出 sampleData/sampleMetadata；到块尾跨块读取；EOF 返回 C.RESULT_END_OF_INPUT")
    }

    override fun release() {
        // M2: 释放缓冲
    }

    companion object {
        val FACTORY = ExtractorsFactory { arrayOf(EavExtractor()) }
    }
}
