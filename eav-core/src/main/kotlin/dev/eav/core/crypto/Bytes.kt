package dev.eav.core.crypto

/**
 * 整数转大端定长字节串（RFC 5869/9180 I2OSP）。
 * 负数按无符号 32 位位模式处理（仅允许 length=4，用于随机 chunkSalt 这类位模式值）。
 */
internal fun i2osp(value: Int, length: Int): ByteArray {
    require(length in 1..4) { "i2osp length must be 1..4, got $length" }
    val v: Long = if (value >= 0) {
        require(value.toLong() < (1L shl (8 * length))) { "value $value does not fit in $length bytes" }
        value.toLong()
    } else {
        require(length == 4) { "negative i2osp value only supported for 4-byte output" }
        value.toLong() and 0xFFFF_FFFFL
    }
    val out = ByteArray(length)
    var cur = v
    for (i in length - 1 downTo 0) {
        out[i] = (cur and 0xff).toByte()
        cur = cur ushr 8
    }
    return out
}

/** 64 位非负整数转大端定长字节串（HPKE nonce 用 12 字节序列表示 seq）。 */
internal fun i2osp64(value: Long, length: Int): ByteArray {
    require(length in 1..16) { "i2osp64 length must be 1..16, got $length" }
    require(value >= 0) { "i2osp64 value must be non-negative, got $value" }
    // length >= 8 时任何非负 Long 必然放得下，避免 1L shl 64 的位移溢出
    if (length < 8) require(value < (1L shl (8 * length))) { "value $value does not fit in $length bytes" }
    val out = ByteArray(length)
    var cur = value
    for (i in length - 1 downTo 0) {
        out[i] = (cur and 0xff).toByte()
        cur = cur ushr 8
    }
    return out
}

/** 等长异或（HPKE nonce = base_nonce XOR seq）。 */
internal fun xor(a: ByteArray, b: ByteArray): ByteArray {
    require(a.size == b.size) { "xor length mismatch: ${a.size} vs ${b.size}" }
    return ByteArray(a.size) { i -> (a[i].toInt() xor b[i].toInt()).toByte() }
}
