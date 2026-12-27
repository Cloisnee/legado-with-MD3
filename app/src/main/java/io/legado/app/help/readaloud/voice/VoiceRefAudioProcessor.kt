package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** A take is indivisible. Validate frames/chunks, never edit the provider's recording. */
class VoiceRefAudioProcessor(private val app: Application) {
    data class Clip(val bytes: ByteArray, val seconds: Double, val ext: String) {
        val mime get() = if (ext == "wav") "audio/wav" else "audio/mpeg"
    }
    fun file(book: String, relative: String): File? {
        if (!matches(book, relative)) return null
        val root = TtsDirProvider.baseDir(app).canonicalFile
        return File(root, relative).takeIf { it.isFile && it.length() > 0 && it.canonicalFile == it }
    }
    fun save(book: String, id: String, clip: Clip): String {
        val relative = path(book, "${id}_${UUID.randomUUID()}", clip.ext)
        val root = TtsDirProvider.baseDir(app).canonicalFile
        val target = File(root, relative)
        check(target.canonicalFile == target)
        publish(target, clip.bytes)
        return relative
    }
    companion object {
        fun publish(target: File, bytes: ByteArray) {
            val parent = requireNotNull(target.absoluteFile.parentFile)
            parent.mkdirs()
            val tmp = File.createTempFile(".part_", ".tmp", parent)
            try {
                tmp.outputStream().use { it.write(bytes); it.fd.sync() }
                check(tmp.renameTo(target)) { "音频写入失败" }
            } finally { tmp.delete() }
        }
        private val safe = Regex("[A-Za-z0-9_-]+")
        fun matches(book: String, relative: String) = book.matches(safe) &&
            relative.matches(Regex("data/audio/$book/voices/[A-Za-z0-9_-]+\\.(wav|mp3)"))
        fun path(book: String, id: String, ext: String = "mp3"): String {
            require(book.matches(safe) && id.matches(safe) && ext in listOf("mp3", "wav")) { "参考音标识不合法" }
            return "data/audio/$book/voices/$id.$ext"
        }
        private val mpeg1 = intArrayOf(0,32,40,48,56,64,80,96,112,128,160,192,224,256,320,0)
        private val mpeg2 = intArrayOf(0,8,16,24,32,40,48,56,64,80,96,112,128,144,160,0)
        private val rates = intArrayOf(44100,48000,32000)
        /** ISO Layer III side information, independent of platform codecs. Track only bytes
         * still available for the next frame, never count headers/side data as reservoir. */
        private class Layer3(private val bytes: ByteArray) {
            private var available = 0
            private var bit = 0
            private fun read(count: Int): Int {
                var result = 0
                repeat(count) {
                    val at = bit++
                    result = (result shl 1) or ((bytes[at ushr 3].toInt() ushr (7 - (at and 7))) and 1)
                }
                return result
            }

            fun validate(pos: Int, size: Int, mpeg1: Boolean, mono: Boolean, protected: Boolean): Int {
                val channels = if (mono) 1 else 2
                val start = pos + if (protected) 6 else 4
                val data = start + if (mpeg1) (if (mono) 17 else 32) else (if (mono) 9 else 17)
                require(data <= pos + size)
                if (protected) {
                    var crc = 0xffff
                    fun feed(i: Int) {
                        val value = bytes[i].toInt()
                        for (shift in 7 downTo 0) {
                            val input = ((crc ushr 15) xor (value ushr shift)) and 1
                            crc = ((crc shl 1) and 0xffff) xor (if (input != 0) 0x8005 else 0)
                        }
                    }
                    feed(pos + 2); feed(pos + 3)
                    for (i in start until data) feed(i)
                    bit = (pos + 4) * 8
                    require(crc == read(16))
                }
                bit = start * 8
                val back = read(if (mpeg1) 9 else 8)
                require(back <= available)
                bit += if (mpeg1) (if (mono) 5 else 3) + 4 * channels else channels
                var used = 0
                repeat(channels * if (mpeg1) 2 else 1) {
                    val length = read(12)
                    val pairs = read(9)
                    require(pairs <= 288 && (pairs == 0 || length > 0))
                    used += length
                    bit += 8 + if (mpeg1) 4 else 9 // gain, scalefac_compress
                    val switched = read(1) == 1
                    if (switched) {
                        val type = read(2)
                        require(type != 0)
                        bit++ // mixed_block_flag
                    }
                    repeat(if (switched) 2 else 3) {
                        val table = read(5)
                        require(table != 4 && table != 14)
                    }
                    if (switched) bit += 9 else require(read(4) + read(3) <= 20)
                    bit += if (mpeg1) 3 else 2
                }
                require(bit == data * 8)
                val capacity = back + pos + size - data
                require(used <= capacity * 8)
                available = (capacity - (used + 7) / 8).coerceAtMost(if (mpeg1) 511 else 255)
                return data
            }
        }

        fun normalize(bytes: ByteArray): Clip = try {
            val buf = ByteBuffer.wrap(bytes)
            fun tag(i: Int, n: Int = 4) = String(bytes, i, n, Charsets.US_ASCII)
            fun u(i: Int) = bytes[i].toInt() and 255
            if (tag(0) == "RIFF") {
                buf.order(ByteOrder.LITTLE_ENDIAN)
                fun word(i: Int) = buf.getShort(i).toInt() and 65535
                require(buf.getInt(4) == bytes.size - 8 && tag(8) == "WAVE")
                var at = 12
                var align = 0
                var rate = 0
                var size = 0
                while (at < bytes.size) {
                    val n = buf.getInt(at + 4)
                    val i = at + 8
                    require(n in 0..(bytes.size - i))
                    when (tag(at)) {
                        "fmt " -> {
                            require(align == 0 && (n == 16 || n >= 18 && word(i+16) + 18 <= n))
                            val code = word(i)
                            val type = if (code == 65534) {
                                require(n >= 40 && word(i+16) >= 22); buf.getInt(i+24)
                            } else code
                            val channels = word(i+2)
                            val hz = buf.getInt(i+4)
                            val bits = word(i+14)
                            require(channels in 1..8 && hz in 4000..384000 &&
                                (type == 1 && bits in setOf(8,16,24,32) || type == 3 && bits in setOf(32,64)))
                            align = channels * bits / 8
                            rate = hz * align
                            require(word(i+12) == align && buf.getInt(i+8) == rate)
                        }
                        "data" -> { require(align != 0 && n > 0 && n % align == 0); size += n }
                    }
                    at = i + n + (n and 1)
                }
                require(at == bytes.size && size > 0)
                Clip(bytes, size.toDouble() / rate, "wav")
            } else {
                var pos = 0
                if (tag(0, 3) == "ID3") {
                    require(u(3) in 2..4 && u(4) != 255)
                    pos = 10 + (6..9).fold(0) { n, i -> require(u(i) < 128); (n shl 7) or u(i) }
                    if (u(3) == 4 && u(5) and 16 != 0) { require(tag(pos,3) == "3DI"); pos += 10 }
                }
                val start = pos
                val sideInfo = Layer3(bytes)
                var infoFrame = false
                var frames = 0
                var expected = 0
                var total = 0
                var hz = 0
                var samples = 0
                while (pos < bytes.size) {
                    if (bytes.size-pos == 128 && tag(pos,3) == "TAG") break
                    val h = u(pos+1)
                    val v = (h shr 3) and 3
                    val b = u(pos+2)
                    val r = (b shr 2) and 3
                    require(u(pos)==255 && h and 224 == 224 && v != 1 && h and 6 == 2 && r != 3)
                    val rate = rates[r] / when (v) { 3 -> 1; 2 -> 2; else -> 4 }
                    require(hz == 0 || hz == rate)
                    hz = rate
                    val kbps = (if (v == 3) mpeg1 else mpeg2)[b shr 4]
                    samples = if (v == 3) 1152 else 576
                    val n = samples * 125 * kbps / rate + ((b shr 1) and 1)
                    require(kbps > 0 && n <= bytes.size - pos)
                    val x = sideInfo.validate(pos, n, v == 3, u(pos+3) shr 6 == 3, h and 1 == 0)
                    if (frames == 0) {
                        if (x+8 <= pos+n && tag(x) in listOf("Xing", "Info")) {
                            infoFrame = true
                            val flags = buf.getInt(x+4)
                            var i = x+8
                            if (flags and 1 != 0) { expected = buf.getInt(i); i += 4 }
                            if (flags and 2 != 0) { total = buf.getInt(i); i += 4 }
                            require(i <= pos+n)
                        } else if (n >= 54 && tag(pos+36) == "VBRI") {
                            total = buf.getInt(pos+46); expected = buf.getInt(pos+50)
                        }
                    }
                    frames++; pos += n
                }
                require(frames > (if (infoFrame) 1 else 0) && (expected == 0 || expected > 0 && frames-expected in 0..1))
                require(total == 0 || total == pos-start || total == bytes.size)
                Clip(bytes, (if (expected > 0) expected else frames).toDouble()*samples/hz, "mp3")
            }
        } catch (_: RuntimeException) { throw IllegalArgumentException("音频无效：请检查 MP3/WAV 格式和完整性") }
    }
}
