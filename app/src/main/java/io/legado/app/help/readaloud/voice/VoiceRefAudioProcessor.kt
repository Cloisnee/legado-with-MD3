package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VoiceRefAudioProcessor(private val app: Application) {
    data class Clip(val bytes: ByteArray, val seconds: Double)
    fun file(book: String, relative: String): File? {
        if (!book.matches(SAFE) || !relative.startsWith("data/audio/$book/voices/") ||
            !relative.substringAfterLast('/').endsWith(".mp3")) return null
        val id = relative.substringAfterLast('/').removeSuffix(".mp3")
        if (!id.matches(SAFE) || relative != path(book, id)) return null
        return File(TtsDirProvider.baseDir(app), relative).takeIf { it.isFile && it.length() > 0 }
    }
    fun save(book: String, id: String, clip: Clip): String {
        val relative = path(book, id)
        val target = File(TtsDirProvider.baseDir(app), relative)
        target.parentFile?.mkdirs()
        val tmp = File(target.path + ".part")
        try {
            tmp.writeBytes(clip.bytes)
            check(tmp.renameTo(target)) { "参考音写入失败" }
        } finally { tmp.delete() }
        return relative
    }
    companion object {
        private val SAFE = Regex("[A-Za-z0-9_-]+")
        fun path(book: String, id: String): String {
            require(book.matches(SAFE) && id.matches(SAFE)) { "参考音标识不合法" }
            return "data/audio/$book/voices/$id.mp3"
        }
        private val mpeg1 = intArrayOf(0,32,40,48,56,64,80,96,112,128,160,192,224,256,320,0)
        private val mpeg2 = intArrayOf(0,8,16,24,32,40,48,56,64,80,96,112,128,144,160,0)
        private val rates = intArrayOf(44100,48000,32000)
        fun normalize(bytes: ByteArray): Clip {
            fun u(i: Int) = bytes[i].toInt() and 255
            require(bytes.size >= 4) { "参考音为空或损坏" }
            val magic = String(bytes, 0, 4, Charsets.US_ASCII)
            if (magic == "RIFF") {
                require(bytes.size >= 44 && String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE")
                val rate = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(28)
                require(rate > 0)
                return Clip(bytes, (bytes.size - 44).toDouble() / rate)
            }
            val trim = bytes.size > 96 * 1024
            var pos = 0
            if (magic.startsWith("ID3") && bytes.size >= 10) {
                pos = 10 + (6..9).fold(0) { n, i -> (n shl 7) or (u(i) and 127) }
            } else require(u(0) == 255 && u(1) and 224 == 224) { "不是 MP3 参考音" }
            val start = pos
            var seconds = 0.0
            while (pos <= bytes.size - 4) {
                val h = u(pos + 1)
                val v = (h shr 3) and 3
                val b = u(pos + 2)
                val r = (b shr 2) and 3
                if (u(pos) != 255 || h and 224 != 224 || v == 1 || h and 6 != 2 || r == 3) break
                val rate = rates[r] / when (v) { 3 -> 1; 2 -> 2; else -> 4 }
                val kbps = (if (v == 3) mpeg1 else mpeg2)[b shr 4]
                val samples = if (v == 3) 1152 else 576
                val size = samples * 125 * kbps / rate + ((b shr 1) and 1)
                val end = seconds + samples.toDouble() / rate
                if (kbps == 0 || pos + size > bytes.size || (trim && end > 9.0000001)) break
                pos += size
                seconds = end
            }
            require(pos > start) { "MP3 帧头或帧长度不合法" }
            if (!trim) return Clip(bytes, seconds)
            return Clip(bytes.copyOfRange(start, pos), seconds)
        }
    }
}
