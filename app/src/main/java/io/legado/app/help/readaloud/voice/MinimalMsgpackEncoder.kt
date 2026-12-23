package io.legado.app.help.readaloud.voice

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** Fish 内联参考音必须为 bin，不能先转 Base64 或 JSON。 */
object MinimalMsgpackEncoder {
    fun encode(value: Any?): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).pack(value) }.toByteArray()
    private fun DataOutputStream.size(n: Int, base: Int, limit: Int, small: Int, medium: Int) {
        when {
            n <= limit -> writeByte(base + n)
            small != 0 && n <= 255 -> { writeByte(small); writeByte(n) }
            n <= 65535 -> { writeByte(medium); writeShort(n) }
            else -> { writeByte(medium + 1); writeInt(n) }
        }
    }
    private fun DataOutputStream.pack(v: Any?) {
        when (v) {
            null -> writeByte(0xc0)
            is Boolean -> writeByte(if (v) 0xc3 else 0xc2)
            is Int -> pack(v.toLong())
            is Long -> when (v) {
                in -32L..127L -> writeByte(v.toInt())
                in 128L..255L -> { writeByte(0xcc); writeByte(v.toInt()) }
                in 256L..65535L -> { writeByte(0xcd); writeShort(v.toInt()) }
                in 65536L..0xffffffffL -> { writeByte(0xce); writeInt(v.toInt()) }
                else -> { writeByte(0xd3); writeLong(v) }
            }
            is Double -> { writeByte(0xcb); writeDouble(v) }
            is ByteArray -> { size(v.size, 0, -1, 0xc4, 0xc5); write(v) }
            is String -> { val b = v.encodeToByteArray(); size(b.size, 0xa0, 31, 0xd9, 0xda); write(b) }
            is List<*> -> { size(v.size, 0x90, 15, 0, 0xdc); v.forEach { pack(it) } }
            is Map<*, *> -> { size(v.size, 0x80, 15, 0, 0xde); v.forEach { (k, item) -> pack(k); pack(item) } }
            else -> error("不支持的 MessagePack 类型")
        }
    }
}
