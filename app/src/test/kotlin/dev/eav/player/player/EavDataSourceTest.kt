package dev.eav.player.player

import android.net.FakeUri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.Test

/** EavDataSource：逻辑明文流视图（顺序读 / 跨块 / seek / EOF / 错钥）。 */
class EavDataSourceTest {

    private fun writeTempFile(bytes: ByteArray): File {
        val file = File.createTempFile("eav-test", ".eav")
        file.deleteOnExit()
        file.writeBytes(bytes)
        return file
    }

    private fun readAll(ds: EavDataSource, chunkSize: Int = 7777): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(chunkSize)
        while (true) {
            val n = ds.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun fullReadEqualsLogicalStream() {
        val built = TestEavBuilder.build()
        val file = writeTempFile(built.file)
        val ds = EavDataSource(file, built.contentKey)
        try {
            val available = ds.open(DataSpec(FakeUri()))
            assertEquals(built.logical.size.toLong(), available)
            // 7777 字节的小缓冲读会跨越 头/块边界、块/块边界
            assertContentEquals(built.logical, readAll(ds))
            // 到尾后再读 → END_OF_INPUT
            assertEquals(C.RESULT_END_OF_INPUT, ds.read(ByteArray(10), 0, 10))
        } finally {
            ds.close()
            file.delete()
        }
    }

    @Test
    fun seekToMidChunkReadsCorrectSlice() {
        val built = TestEavBuilder.build()
        val file = writeTempFile(built.file)
        val ds = EavDataSource(file, built.contentKey)
        try {
            // 从 chunk1 明文中段开始（跨过块边界后的任意偏移）
            val chunk1Start = built.header.headerSize + built.chunkPlaintexts[0].size
            val mid = chunk1Start + 10
            ds.open(DataSpec(FakeUri(), /* position = */ mid.toLong(), C.LENGTH_UNSET.toLong()))
            val got = readAll(ds, chunkSize = 100)
            assertContentEquals(built.logical.copyOfRange(mid, built.logical.size), got)
        } finally {
            ds.close()
            file.delete()
        }
    }

    @Test
    fun wrongKeyFailsHeaderVerification() {
        val built = TestEavBuilder.build()
        val file = writeTempFile(built.file)
        val ds = EavDataSource(file, ByteArray(32) { 9 })
        try {
            assertFailsWith<IOException> { ds.open(DataSpec(FakeUri())) }
        } finally {
            ds.close()
            file.delete()
        }
    }

    @Test
    fun truncatedFileFailsCleanly() {
        val built = TestEavBuilder.build()
        val file = writeTempFile(built.file.copyOf(built.file.size - 100)) // 砍掉最后一块的一部分
        val ds = EavDataSource(file, built.contentKey)
        try {
            // 头仍然完整 → open 成功，读到块尾时解密失败/EOF
            ds.open(DataSpec(FakeUri()))
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var failure: IOException? = null
            try {
                while (true) {
                    val n = ds.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                failure = e
            }
            // 要么读到截断处抛 IOException（块密文不完整/认证失败），要么提前 END
            val total = out.size()
            if (failure == null) {
                kotlin.test.assertTrue(total < built.logical.size, "截断文件不应读出完整逻辑流")
            }
        } finally {
            ds.close()
            file.delete()
        }
    }
}
