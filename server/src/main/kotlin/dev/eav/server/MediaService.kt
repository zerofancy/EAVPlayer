package dev.eav.server

import dev.eav.core.EavConstants
import dev.eav.core.crypto.Hpke
import dev.eav.core.format.CoverInput
import dev.eav.core.format.CoverMime
import dev.eav.core.format.EavBlob
import dev.eav.core.format.EavReader
import dev.eav.core.format.EavRemux
import dev.eav.core.hexToBytes
import dev.eav.core.mp4.Mp4Parser
import dev.eav.core.toHex
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class MediaEntry(
    val id: String,        // uuid hex，与容器内 fileUuid 一致
    val title: String,
    val kind: String,      // image | audio | video
    val size: Long,        // EAV 文件总字节数
    val payloadSize: Long,  // 加密前负载字节数
    val createdAt: Long,
    /** base64(nonce(12) || AES-256-GCM(masterKey, contentKey)) —— content key 静态加密存储 */
    val wrappedKey: String,
    val durationMs: Long = 0L,
    val hasCover: Boolean = false,
    val hasPreview: Boolean = false,
)

/** 对外暴露的媒体元数据 DTO（不含服务端内部 wrappedKey）。 */
@Serializable
data class MediaItemDto(
    val id: String,
    val title: String,
    val kind: String,
    val size: Long,
    val payloadSize: Long,
    val createdAt: Long,
    val durationMs: Long = 0L,
    val hasCover: Boolean = false,
    val hasPreview: Boolean = false,
)

fun MediaEntry.toPublicDto(): MediaItemDto = MediaItemDto(
    id = id,
    title = title,
    kind = kind,
    size = size,
    payloadSize = payloadSize,
    createdAt = createdAt,
    durationMs = durationMs,
    hasCover = hasCover,
    hasPreview = hasPreview,
)

/**
 * 媒体库 + 密钥服务（单用户）。
 *
 * 密钥层级：
 *   master.key（服务端，静态加密 content key）
 *     └─ content key（每文件一个，AES-256-GCM 加密 chunk）
 *          ├─ HPKE 封装 → 客户端 X25519 公钥（播放时下发）
 *          └─ 派生 header MAC 密钥（HKDF）
 */
class MediaService(val dataDir: File, private val password: String) {

    private val mediaDir = File(dataDir, "media").apply { mkdirs() }
    private val masterKeyFile = File(dataDir, "master.key")
    private val libraryFile = File(dataDir, "library.json")
    private val pubkeyFile = File(dataDir, "client-pubkey.bin")

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val random = SecureRandom()
    private val masterKey: ByteArray = loadOrCreateMasterKey()

    private val entries = ConcurrentHashMap<String, MediaEntry>()
    private val tokens = ConcurrentHashMap<String, Long>() // token -> 过期时间戳
    @Volatile
    private var clientPubKey: ByteArray? = loadPubkey()

    init {
        loadLibrary()
    }

    // ------------------------------------------------------------------
    // 认证（单用户口令 → Bearer token）
    // ------------------------------------------------------------------

    fun login(pw: String): String {
        if (pw != password) throw UnauthorizedException("bad password")
        val token = randomHex(32)
        tokens[token] = System.currentTimeMillis() + TOKEN_TTL_MS
        return token
    }

    fun requireAuth(authorizationHeader: String?) {
        val token = authorizationHeader
            ?.removePrefix("Bearer")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw UnauthorizedException("missing bearer token")
        val exp = tokens[token] ?: throw UnauthorizedException("invalid token")
        if (exp < System.currentTimeMillis()) {
            tokens.remove(token)
            throw UnauthorizedException("token expired")
        }
    }

    // ------------------------------------------------------------------
    // 客户端公钥（注册时绑定到登录态，防止公钥替换攻击）
    // ------------------------------------------------------------------

    fun putPubkey(raw: ByteArray) {
        if (raw.size != 32) throw BadRequestException("X25519 public key must be 32 bytes, got ${raw.size}")
        pubkeyFile.writeBytes(raw)
        clientPubKey = raw
    }

    fun getPubkey(): ByteArray =
        clientPubKey ?: throw UnauthorizedException("no public key registered; PUT /api/me/pubkey first")

    // ------------------------------------------------------------------
    // 入库（当前为 blob 模式：图片/音频整负载单 chunk；视频 remux 属于 M1）
    // ------------------------------------------------------------------

    fun ingestBlob(title: String, kind: String, payload: ByteArray, cover: CoverInput? = null): MediaEntry {
        val effectiveCover = cover ?: if (kind == "image") MediaPreprocessor.generateImageCover(payload) else null
        return ingestStream(title, kind, payload.size.toLong(), payload.inputStream(), effectiveCover)
    }

    /**
     * 流式入库：边读边加密写盘，内存 O(缓冲区)，可承受 GB 级负载。
     * 上传基建（UploadService.complete）与小文件 multipart 入口共用此管线。
     */
    fun ingestStream(
        title: String,
        kind: String,
        payloadSize: Long,
        input: InputStream,
        cover: CoverInput? = null,
    ): MediaEntry {
        if (kind !in SUPPORTED_KINDS) throw BadRequestException("kind must be one of $SUPPORTED_KINDS")
        if (kind == "video") {
            throw ApiException(HttpStatusCode.BadRequest, "视频请走 /api/uploads 会话上传（大文件断点续传）或 eav-cli")
        }
        if (payloadSize <= 0) throw BadRequestException("empty payload")

        val uuid = randomBytes(16)
        val contentKey = randomBytes(32)
        val chunkSalt = random.nextInt()

        val id = uuid.toHex()
        val file = File(mediaDir, "$id.eav")
        FileOutputStream(file).use { out ->
            EavBlob.encryptStream(contentKey, uuid, chunkSalt, EavConstants.FLAG_BLOB, payloadSize, input, out, cover = cover)
        }

        val entry = MediaEntry(
            id = id,
            title = title.ifBlank { "untitled" },
            kind = kind,
            size = file.length(),
            payloadSize = payloadSize,
            createdAt = System.currentTimeMillis(),
            wrappedKey = wrapKey(contentKey),
            hasCover = cover != null,
            hasPreview = false,
        )
        entries[id] = entry
        saveLibrary()
        return entry
    }

    /**
     * 视频入库（M1c + M4）：
     * - MP4 remux（按 GOP 切 chunk、提取 csd、逐块加密，不重编码）；
     * - 封面图嵌入 `.eav`（支持自定义封面，未传时自动抽取视频帧）；
     * - 独立预处理生成加密进度预览图包 `<id>.preview.eavp`。
     */
    fun ingestVideoFile(
        title: String,
        originalSize: Long,
        mp4: File,
        cover: CoverInput? = null,
    ): MediaEntry {
        if (!mp4.exists()) throw BadRequestException("mp4 not found: $mp4")
        val uuid = randomBytes(16)
        val contentKey = randomBytes(32)
        val chunkSalt = random.nextInt()

        val doc = Mp4Parser.parse(mp4)
        val durationMs = (doc.tracks.maxOfOrNull { it.durationUs } ?: 0L) / 1000L
        val effectiveCover = cover ?: MediaPreprocessor.extractVideoCover(mp4, durationMs)

        val id = uuid.toHex()
        val file = File(mediaDir, "$id.eav")
        FileOutputStream(file).use { out ->
            EavRemux.mux(doc, mp4, contentKey, uuid, chunkSalt, out, cover = effectiveCover)
        }

        val previewEncrypted = MediaPreprocessor.generateVideoPreviewPack(mp4, durationMs, contentKey, uuid)
        val hasPreview = if (previewEncrypted != null) {
            File(mediaDir, "$id.preview.eavp").writeBytes(previewEncrypted)
            true
        } else {
            false
        }

        val entry = MediaEntry(
            id = id,
            title = title.ifBlank { "untitled" },
            kind = "video",
            size = file.length(),
            payloadSize = originalSize,
            createdAt = System.currentTimeMillis(),
            wrappedKey = wrapKey(contentKey),
            durationMs = durationMs,
            hasCover = effectiveCover != null,
            hasPreview = hasPreview,
        )
        entries[id] = entry
        saveLibrary()
        return entry
    }

    // ------------------------------------------------------------------
    // 查询 / 读取
    // ------------------------------------------------------------------

    fun library(): List<MediaEntry> = entries.values.sortedByDescending { it.createdAt }

    fun entry(id: String): MediaEntry = entries[id] ?: throw NotFoundException("no such file: $id")

    /** 读取明文头（前 48 字节解析 headerSize 后整段读出，含 MAC）。 */
    fun headerBytes(id: String): ByteArray {
        val file = mediaFile(id)
        RandomAccessFile(file, "r").use { raf ->
            val head = ByteArray(EavConstants.PREFIX_SIZE)
            raf.readFully(head)
            val prefix = EavReader.parsePrefix(head)
            if (prefix.headerSize < EavConstants.PREFIX_SIZE || prefix.headerSize > MAX_HEADER_SIZE) {
                throw BadRequestException("implausible header size ${prefix.headerSize}")
            }
            val all = ByteArray(prefix.headerSize)
            raf.seek(0)
            raf.readFully(all)
            return all
        }
    }

    /** 读取内嵌在 `.eav` 中的加密封面切片（直接按 header.coverRecord 偏移读密文，服务端不解密）。 */
    fun coverBytes(id: String): Pair<ByteArray, CoverMime> {
        val file = mediaFile(id)
        val header = EavReader.parse(headerBytes(id))
        val cover = header.cover ?: throw NotFoundException("no cover embedded for $id")
        val bytes = ByteArray(cover.size)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(cover.offset)
            raf.readFully(bytes)
        }
        return bytes to cover.mime
    }

    /** 获取视频进度预览图加密包 `<id>.preview.eavp`。 */
    fun previewFile(id: String): File {
        if (!ID_REGEX.matches(id)) throw BadRequestException("bad file id")
        val file = File(mediaDir, "$id.preview.eavp")
        if (!file.exists()) throw NotFoundException("no preview pack for $id")
        return file
    }

    /** 用注册的客户端公钥 HPKE 封装 content key 下发。info/aad 均绑定 fileUuid。 */
    fun keyEnvelope(id: String): ByteArray {
        val entry = entry(id)
        val contentKey = unwrapKey(entry.wrappedKey)
        val uuid = id.hexToBytes()
        val info = EavConstants.hpkeInfo(uuid)
        return Hpke.sealToPublicKey(getPubkey(), info, contentKey, aad = info)
    }

    /** 流式数据切片描述：由路由层按块写出，避免大文件或大 Range 读入整块内存。 */
    class DataSlice(
        val file: File,
        val start: Long,
        val length: Long,
        val status: HttpStatusCode,
        val contentRange: String?,
    )

    /** Range 请求解析与切片定位（单区间；不支持多区间；流式写出不整文件进内存）。 */
    fun readData(id: String, rangeHeader: String?): DataSlice {
        val file = mediaFile(id)
        val len = file.length()
        if (rangeHeader == null) {
            return DataSlice(file, 0L, len, HttpStatusCode.OK, null)
        }
        val match = RANGE_REGEX.matchEntire(rangeHeader.trim())
            ?: throw BadRequestException("unsupported Range: $rangeHeader")
        val start = match.groupValues[1].toLongOrNull()
            ?: throw BadRequestException("invalid Range start: $rangeHeader")
        val endRaw = match.groupValues[2]
        val endIncl = if (endRaw.isEmpty()) {
            len - 1
        } else {
            val parsed = endRaw.toLongOrNull()
                ?: throw BadRequestException("invalid Range end: $rangeHeader")
            parsed.coerceAtMost(len - 1)
        }
        if (len == 0L || start > endIncl || start >= len) {
            return DataSlice(file, 0L, 0L, HttpStatusCode.RequestedRangeNotSatisfiable, "bytes */$len")
        }
        val count = endIncl - start + 1L
        return DataSlice(file, start, count, HttpStatusCode.PartialContent, "bytes $start-$endIncl/$len")
    }

    // ------------------------------------------------------------------
    // 密钥材料
    // ------------------------------------------------------------------

    private fun wrapKey(contentKey: ByteArray): String {
        val nonce = randomBytes(12)
        return Base64.getEncoder().encodeToString(nonce + gcm(contentKey = masterKey, nonce = nonce, data = contentKey, encrypt = true))
    }

    private fun unwrapKey(wrappedB64: String): ByteArray {
        val data = Base64.getDecoder().decode(wrappedB64)
        require(data.size > 12) { "bad wrapped key" }
        return gcm(contentKey = masterKey, nonce = data.copyOfRange(0, 12), data = data.copyOfRange(12, data.size), encrypt = false)
    }

    private fun gcm(contentKey: ByteArray, nonce: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val mode = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        cipher.init(mode, SecretKeySpec(contentKey, "AES"), GCMParameterSpec(128, nonce))
        return cipher.doFinal(data)
    }

    private fun loadOrCreateMasterKey(): ByteArray {
        if (masterKeyFile.exists()) {
            val key = masterKeyFile.readBytes()
            require(key.size == 32) { "master.key must be 32 bytes" }
            return key
        }
        val key = randomBytes(32)
        masterKeyFile.writeBytes(key)
        return key
    }

    private fun loadPubkey(): ByteArray? =
        if (pubkeyFile.exists() && pubkeyFile.length() == 32L) pubkeyFile.readBytes() else null

    // ------------------------------------------------------------------
    // 元数据持久化（library.json）
    // ------------------------------------------------------------------

    @Synchronized
    private fun loadLibrary() {
        if (!libraryFile.exists()) return
        val snapshot = json.decodeFromString<LibraryList>(libraryFile.readText())
        snapshot.entries.forEach { entries[it.id] = it }
    }

    @Synchronized
    private fun saveLibrary() {
        libraryFile.writeText(json.encodeToString(LibraryList(entries.values.toList())))
    }

    private fun mediaFile(id: String): File {
        if (!ID_REGEX.matches(id)) throw BadRequestException("bad file id")
        val file = File(mediaDir, "$id.eav")
        if (!file.exists()) throw NotFoundException("no such file: $id")
        return file
    }

    private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }
    private fun randomHex(n: Int): String = randomBytes(n).toHex()

    companion object {
        private const val TOKEN_TTL_MS = 24L * 60 * 60 * 1000
        private const val MAX_HEADER_SIZE = 64 * 1024 * 1024
        private val SUPPORTED_KINDS = setOf("image", "audio", "video")
        private val RANGE_REGEX = Regex("bytes=(\\d+)-(\\d*)")
        private val ID_REGEX = Regex("[0-9a-f]{32}")
    }
}

@Serializable
data class LibraryList(val entries: List<MediaEntry> = emptyList())
