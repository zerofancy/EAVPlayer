package dev.eav.player.player

import android.net.FakeUri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import dev.eav.core.hexToBytes
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.format.EavReader
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * 真实 .eav 文件（M1c 产物，路径存在时才跑）：
 * EavDataSource 流式读出的逻辑明文必须与「按 chunk 表独立解密」的结果逐字节一致。
 * 用于隔离"流视图层"与"Extractor/ExoPlayer 交互层"的问题。
 */
class RealFileDataSourceTest {

    private val eav = File("/tmp/eav-m1c/full.eav")
    private val keyFile = File("/tmp/eav-m1c/full.eav.key")

    @Test
    fun streamingViewMatchesIndependentDecryption() {
        assumeTrue("测试文件不存在，跳过", eav.exists() && keyFile.exists())
        val contentKey = keyFile.readText().trim().hexToBytes()

        // ---- 独立计算期望明文（不经过 EavDataSource）----
        val headerBytes: ByteArray
        val expected = java.io.ByteArrayOutputStream()
        RandomAccessFile(eav, "r").use { raf ->
            val prefix = ByteArray(48)
            raf.readFully(prefix)
            val p = EavReader.parsePrefix(prefix)
            headerBytes = ByteArray(p.headerSize).also { raf.seek(0); raf.readFully(it) }
            expected.write(headerBytes)
            // 只解前两块（约660KB），足以覆盖头/块/块三种边界
            val header = EavReader.parseAndVerify(headerBytes, contentKey)
            val cipher = ChunkCipher(contentKey, header.fileUuid, header.chunkSalt)
            for (i in 0..1) {
                val e = header.chunks[i]
                val ct = ByteArray(e.size).also { raf.seek(e.offset); raf.readFully(it) }
                expected.write(cipher.open(i, ct))
            }
        }
        val want = expected.toByteArray()

        // ---- EavDataSource 流式读取（小缓冲，强制跨边界）----
        val ds = EavDataSource(eav, contentKey)
        try {
            val available = ds.open(DataSpec(FakeUri()))
            assertTrue(available >= want.size, "可读长度 $available < 期望 ${want.size}")
            val got = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4093) // 质数缓冲，频繁跨界
            while (got.size() < want.size) {
                val n = ds.read(buf, 0, buf.size)
                if (n == C.RESULT_END_OF_INPUT) break
                got.write(buf, 0, n)
            }
            val actual = got.toByteArray().copyOf(want.size)
            // 找到首个差异点便于定位
            var diff = -1
            for (i in want.indices) {
                if (want[i] != actual[i]) { diff = i; break }
            }
            if (diff >= 0) {
                val w = want.copyOfRange(diff, minOf(diff + 16, want.size)).toHex()
                val g = actual.copyOfRange(diff, minOf(diff + 16, actual.size)).toHex()
                throw AssertionError("逻辑流在偏移 $diff 处不一致: want=$w got=$g")
            }
            assertEquals(want.size, actual.size)
        } finally {
            ds.close()
        }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
