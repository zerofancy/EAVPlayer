package dev.eav.cli

import dev.eav.core.EavConstants
import dev.eav.core.crypto.ChunkCipher
import dev.eav.core.crypto.Hpke
import dev.eav.core.format.CoverInput
import dev.eav.core.format.EavBlob
import dev.eav.core.format.EavCover
import dev.eav.core.format.EavReader
import dev.eav.core.format.EavRemux
import dev.eav.core.toHex
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.security.SecureRandom
import java.util.Base64

@Serializable
data class KeyPairFile(val privateKey: String, val publicKey: String)

/**
 * eav-cli —— 离线工具：密钥生成 / 整体负载加密 / 文件检视。
 *
 * 用法：
 *   eav-cli keygen  [--out pair.json]
 *   eav-cli encrypt --in <file> --out <file.eav> [--kind image|audio]
 *   eav-cli inspect <file.eav> [--keyfile <file.eav.key>] [--pair pair.json]
 */
fun main(args: Array<String>) {
    when (args.firstOrNull()) {
        "keygen" -> keygen(args.drop(1))
        "encrypt" -> encrypt(args.drop(1))
        "inspect" -> inspect(args.drop(1))
        else -> {
            println(USAGE)
        }
    }
}

private const val USAGE = """
EAV CLI
  keygen  [--out pair.json]
      生成 X25519 密钥对（模拟 Android 客户端的设备密钥）

  encrypt --in <file> --out <file.eav> [--kind image|audio|video] [--cover <image>]
      image|audio：整体负载封装为单 chunk 的 EAV 文件
      video：MP4 remux（按 GOP 切 chunk、提取 csd，不重编码）
      --cover：可选，嵌入加密封面图（JPEG/PNG/WEBP）
      同时写出 <file.eav.key>（content key 十六进制，供 inspect 验证）

  inspect <file.eav> [--keyfile <file.eav.key>]
      解析并校验头部 MAC，解密并展示 chunk 概要
"""

private fun flagValue(args: List<String>, name: String, default: String? = null): String {
    val i = args.indexOf(name)
    if (i < 0) return default ?: error("missing argument $name")
    if (i + 1 >= args.size) error("missing value for $name")
    return args[i + 1]
}

private fun keygen(args: List<String>) {
    val out = File(flagValue(args, "--out", "pair.json"))
    val (sk, pk) = Hpke.generateX25519KeyPair()
    val json = Json { prettyPrint = true }
    out.writeText(
        json.encodeToString(
            KeyPairFile.serializer(),
            KeyPairFile(
                privateKey = Base64.getEncoder().encodeToString(sk),
                publicKey = Base64.getEncoder().encodeToString(pk),
            ),
        ),
    )
    println("private key -> ${out.path} (base64, 32 bytes each)")
    println("publicKey  = ${pk.toHex()}")
}

private fun encrypt(args: List<String>) {
    val input = File(flagValue(args, "--in"))
    val output = File(flagValue(args, "--out"))
    val kind = flagValue(args, "--kind", "image")
    val coverPath = args.indexOf("--cover").takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
    val cover = coverPath?.let { p ->
        val f = File(p)
        require(f.exists()) { "cover file not found: $f" }
        CoverInput(f.readBytes())
    }
    require(kind in setOf("image", "audio", "video")) { "--kind must be image|audio|video" }

    val contentKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
    val uuid = ByteArray(16).also { SecureRandom().nextBytes(it) }
    val salt = SecureRandom().nextInt()

    when (kind) {
        "video" -> {
            // M1c/M4：MP4 remux —— 不重编码，按 GOP 切 chunk 逐块加密，可选内嵌封面
            val stats = java.io.FileOutputStream(output).use { out ->
                EavRemux.mux(input, contentKey, uuid, salt, out, cover = cover)
            }
            println("wrote ${output.path} (${stats.outputBytes} bytes from ${input.length()})")
            println("tracks=${stats.tracks} chunks=${stats.chunks} " +
                "videoSamples=${stats.videoSamples} audioSamples=${stats.audioSamples} " +
                "keyframeChunks=${stats.keyframeChunks} durationUs=${stats.durationUs}")
        }
        else -> {
            val payload = input.readBytes()
            val fileBytes = EavBlob.encrypt(contentKey, uuid, salt, EavConstants.FLAG_BLOB, payload, cover = cover)
            output.writeBytes(fileBytes)
            println("wrote ${output.path} (${fileBytes.size} bytes, ${payload.size} -> +16 tag)")
        }
    }
    if (cover != null) {
        println("cover       = embedded (${cover.mime.mimeType}, ${cover.bytes.size} bytes)")
    }
    File(output.path + ".key").writeText(contentKey.toHex())
    println("content key -> ${output.path}.key")
    println("fileUuid    = ${uuid.toHex()}")
}

private fun inspect(args: List<String>) {
    val file = File(args.firstOrNull() ?: error("missing file argument"))
    val keyFile = File(flagValue(args, "--keyfile", file.path + ".key"))
    require(file.exists()) { "no such file: $file" }

    val bytes = file.readBytes()
    val prefix = EavReader.parsePrefix(bytes)
    println("magic      : EAV1 v${prefix.version}")
    println("flags      : 0x${prefix.flags.toString(16)}" + if (prefix.flags and EavConstants.FLAG_BLOB != 0) " (blob)" else "")
    println("fileUuid   : ${prefix.fileUuid.toHex()}")
    println("headerSize : ${prefix.headerSize}")
    println("chunkCount : ${prefix.chunkCount}")
    println("chunkSalt  : 0x${Integer.toUnsignedString(prefix.chunkSalt, 16)}")
    println("trackCount : ${prefix.trackCount}")
    println("durationUs : ${prefix.totalDurationUs}")

    if (keyFile.exists()) {
        val contentKey = keyFile.readText().trim().hexToBytesLocal()
        val header = EavReader.parseAndVerify(bytes, contentKey)
        println("header MAC : OK")
        header.cover?.let { c ->
            val encCover = bytes.copyOfRange(c.offset.toInt(), c.offset.toInt() + c.size)
            val plainCover = EavCover.decrypt(contentKey, header.fileUuid, encCover)
            println("cover      : ${c.mime.mimeType}, offset=${c.offset}, encSize=${c.size}, plainSize=${plainCover.size} (GCM OK)")
        }
        header.chunks.forEachIndexed { i, c ->
            println("  chunk[$i] offset=${c.offset} size=${c.size} startUs=${c.startUs}")
        }
        val decrypted = EavReader.decryptAll(header, contentKey, bytes)
        decrypted.forEachIndexed { i, pt ->
            println("  chunk[$i] plaintext ${pt.size} bytes, head=${pt.copyOf(minOf(16, pt.size)).toHex()}")
        }
        if (header.chunks.isNotEmpty() && !header.isBlob) {
            // 分帧样本摘要（M1 视频模式用）
            val reader = SampleReaderSummary(decrypted[0])
            println("  chunk[0] samples: $reader")
        }
    } else {
        println("header MAC : skipped (no keyfile at $keyFile)")
    }
}

private class SampleReaderSummary(private val data: ByteArray) {
    override fun toString(): String {
        val r = dev.eav.core.format.SampleFraming.Reader(data)
        var count = 0
        var keys = 0
        while (r.hasNext()) {
            val s = r.next()
            count++
            if (s.keyframe) keys++
        }
        return "$count samples ($keys keyframes)"
    }
}

private fun String.hexToBytesLocal(): ByteArray =
    chunked(2).map { it.toInt(16).toByte() }.toByteArray()
