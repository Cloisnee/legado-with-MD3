package io.legado.app.data.repository

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.github.jing332.compat.fs.TtsDirProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * 人物寸照存储：读取、有效性/像素上限校验、EXIF 校正、WEBP 压缩与临时文件原子替换全在这里。
 * 界面层只传 Uri/人物 id，不直接碰 File/Bitmap；失败以真实原因抛给调用方，界面不做兜底猜测。
 */
class RaPortraitRepository(private val app: Application) {

    fun dir(bookKey: String): File =
        File(File(TtsDirProvider.baseDir(app), "data/portraits"), bookKey)

    fun fileOf(bookKey: String, characterId: String): File = File(dir(bookKey), "$characterId.webp")

    suspend fun save(bookKey: String, characterId: String, uri: Uri): String =
        withContext(Dispatchers.IO) {
            val bytes = app.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("无法读取图片")
            if (bytes.size > MAX_INPUT_BYTES) error("图片过大")

            val orientation = runCatching {
                ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("不是有效图片")
            if (bounds.outWidth.toLong() * bounds.outHeight > MAX_PIXELS) error("图片分辨率过大")
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_EDGE) sample *= 2

            val decoded = BitmapFactory.decodeByteArray(
                bytes, 0, bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: error("图片解码失败")
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            }
            val bitmap = if (matrix.isIdentity) decoded else
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)

            val dir = dir(bookKey).apply { mkdirs() }
            val target = File(dir, "$characterId.webp")
            var quality = 88
            var payload: ByteArray
            do {
                val out = ByteArrayOutputStream()
                @Suppress("DEPRECATION")
                bitmap.compress(Bitmap.CompressFormat.WEBP, quality, out)
                payload = out.toByteArray()
                quality -= 10
            } while (payload.size > MAX_OUTPUT_BYTES && quality >= 40)

            val tmp = File(dir, "$characterId.webp.tmp")
            tmp.writeBytes(payload)
            if (!tmp.renameTo(target)) tmp.copyTo(target, overwrite = true)
            tmp.delete()
            target.absolutePath
        }

    fun delete(bookKey: String, characterId: String) {
        fileOf(bookKey, characterId).delete()
    }

    private companion object {
        const val MAX_INPUT_BYTES = 20 * 1024 * 1024
        const val MAX_OUTPUT_BYTES = 2 * 1024 * 1024
        const val MAX_EDGE = 1024
        const val MAX_PIXELS = 40_000_000L
    }
}
