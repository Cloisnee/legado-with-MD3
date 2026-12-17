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

/** Owns validated, normalized image files under the application data root. */
class VisualAssetStorage(private val app: Application) {
    data class StoredImage(val relativePath:String,val width:Int,val height:Int,val byteCount:Int)
    private fun bookDir(book:String):File { require(Regex("[A-Za-z0-9_-]{1,160}").matches(book));return File(TtsDirProvider.baseDir(app),"data/visual/$book") }
    suspend fun saveImage(bookKey:String,subDir:String,fileStem:String,rawBytes:ByteArray,maxEdge:Int):StoredImage=withContext(Dispatchers.IO) {
        require(subDir=="portraits"||subDir=="shots"||bookKey=="_styles"&&subDir.isEmpty());require(Regex("[A-Za-z0-9_-]{1,180}").matches(fileStem));require(maxEdge in 1..1600)
        require(rawBytes.isNotEmpty()&&rawBytes.size<=32*1024*1024) { "图片数据无效或过大" }
        val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true };BitmapFactory.decodeByteArray(rawBytes,0,rawBytes.size,bounds)
        require(bounds.outWidth>0&&bounds.outHeight>0&&bounds.outWidth.toLong()*bounds.outHeight<=40_000_000L) { "不是合法图片或像素超过 40MP" }
        val orientation=runCatching { ExifInterface(ByteArrayInputStream(rawBytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(1)
        var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/sample>maxEdge) sample*=2
        val decoded=BitmapFactory.decodeByteArray(rawBytes,0,rawBytes.size,BitmapFactory.Options().apply { inSampleSize=sample })?:error("图片解码失败")
        val matrix=Matrix();when(orientation){ExifInterface.ORIENTATION_ROTATE_90->matrix.postRotate(90f);ExifInterface.ORIENTATION_ROTATE_180->matrix.postRotate(180f);ExifInterface.ORIENTATION_ROTATE_270->matrix.postRotate(270f);ExifInterface.ORIENTATION_FLIP_HORIZONTAL->matrix.postScale(-1f,1f);ExifInterface.ORIENTATION_FLIP_VERTICAL->matrix.postScale(1f,-1f)}
        val fixed=if(matrix.isIdentity) decoded else Bitmap.createBitmap(decoded,0,0,decoded.width,decoded.height,matrix,true)
        val dir=File(bookDir(bookKey),subDir).apply { mkdirs() };val target=File(dir,"$fileStem.webp");var quality=86;var bytes:ByteArray
        do {
            val out=ByteArrayOutputStream()
            @Suppress("DEPRECATION") fixed.compress(Bitmap.CompressFormat.WEBP,quality,out)
            bytes=out.toByteArray()
            if(bytes.size<=1_572_864||quality<=1)break
            quality=(quality-8).coerceAtLeast(1)
        } while(true)
        require(bytes.size<=1_572_864) { "压缩后图片仍超过 1.5MB" }
        val width=fixed.width;val height=fixed.height
        val tmp=File(dir,"$fileStem.webp.tmp");tmp.writeBytes(bytes)
        try {
            java.nio.file.Files.move(tmp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (_:java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(tmp.toPath(),target.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        if(fixed!==decoded)fixed.recycle();decoded.recycle()
        StoredImage(target.relativeTo(TtsDirProvider.baseDir(app)).path,width,height,bytes.size)
    }
    suspend fun readAsReferenceJpeg(relPath:String,maxEdge:Int=768):ByteArray?=withContext(Dispatchers.IO) {
        val root=TtsDirProvider.baseDir(app).canonicalFile;val requested=File(relPath);val file=(if(requested.isAbsolute)requested else File(root,relPath)).canonicalFile
        if(!file.path.startsWith(root.path+File.separator)||!file.isFile)return@withContext null
        val bytes=file.readBytes();val bounds=BitmapFactory.Options().apply { inJustDecodeBounds=true };BitmapFactory.decodeByteArray(bytes,0,bytes.size,bounds)
        if(bounds.outWidth<=0||bounds.outHeight<=0)return@withContext null
        var sample=1;while(maxOf(bounds.outWidth,bounds.outHeight)/sample>maxEdge)sample*=2
        val bitmap=BitmapFactory.decodeByteArray(bytes,0,bytes.size,BitmapFactory.Options().apply{inSampleSize=sample})?:return@withContext null
        ByteArrayOutputStream().use { out->bitmap.compress(Bitmap.CompressFormat.JPEG,82,out);bitmap.recycle();out.toByteArray() }
    }
    suspend fun saveFromUri(bookKey:String,subDir:String,fileStem:String,uri:Uri,maxEdge:Int):StoredImage=withContext(Dispatchers.IO) {
        val bytes=app.contentResolver.openInputStream(uri)?.use { it.readBytes() }?:error("无法读取相册图片");saveImage(bookKey,subDir,fileStem,bytes,maxEdge)
    }
    fun displayPath(relativePath:String):String=File(relativePath).let { if(it.isAbsolute)it.absolutePath else File(TtsDirProvider.baseDir(app),relativePath).absolutePath }
    fun delete(relativePath:String):Boolean {
        val root=File(TtsDirProvider.baseDir(app),"data/visual").canonicalFile;val requested=File(relativePath);val file=(if(requested.isAbsolute)requested else File(TtsDirProvider.baseDir(app),relativePath)).canonicalFile
        return file.path.startsWith(root.path+File.separator)&&(!file.exists()||file.delete())
    }
    fun deleteBook(book:String):Boolean { val dir=bookDir(book);return !dir.exists()||dir.deleteRecursively() }
}
