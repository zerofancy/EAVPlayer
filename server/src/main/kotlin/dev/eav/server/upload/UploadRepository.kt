package dev.eav.server.upload

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class UploadList(val records: List<UploadRecord> = emptyList())

/**
 * 上传会话持久化 + 暂存文件管理。
 * - 记录：data/uploads.json（与 library.json 同款 JSON 持久化）
 * - 暂存：data/uploads/<uploadId>.part（分块按 offset 写入，GCM 固化后删除）
 */
class UploadRepository(dataDir: File) {

    private val uploadsDir = File(dataDir, "uploads").apply { mkdirs() }
    private val recordsFile = File(dataDir, "uploads.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val records = ConcurrentHashMap<String, UploadRecord>()

    init {
        if (recordsFile.exists()) {
            json.decodeFromString<UploadList>(recordsFile.readText()).records.forEach {
                // 崩溃恢复：处理中被打断的会话退回 UPLOADING，客户端可重新 complete
                records[it.id] = if (it.status == "VERIFYING") it.copy(status = "UPLOADING") else it
            }
        }
    }

    fun stagingFile(id: String): File = File(uploadsDir, "$id.part")

    fun all(): List<UploadRecord> = records.values.sortedByDescending { it.createdAt }

    fun get(id: String): UploadRecord? = records[id]

    fun findByIdempotencyKey(key: String): UploadRecord? =
        records.values.firstOrNull { it.idempotencyKey == key }

    @Synchronized
    fun save(record: UploadRecord) {
        records[record.id] = record
        persist()
    }

    @Synchronized
    fun delete(id: String) {
        records.remove(id)
        stagingFile(id).delete()
        persist()
    }

    /** 分块写入暂存文件（offset 定位，重写同一 offset 即幂等）。 */
    @Synchronized
    fun writeChunk(id: String, offset: Long, data: ByteArray) {
        RandomAccessFile(stagingFile(id), "rw").use { raf ->
            raf.seek(offset)
            raf.write(data)
        }
    }

    private fun persist() {
        recordsFile.writeText(json.encodeToString(UploadList(all())))
    }
}
