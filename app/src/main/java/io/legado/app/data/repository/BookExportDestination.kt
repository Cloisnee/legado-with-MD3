package io.legado.app.data.repository

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A provider can only receive an archive we created in this operation, never a picked file. */
internal interface ExportDirectory {
    data class Child(val id: String, val name: String, val size: Long?, val writable: Boolean, val removable: Boolean)
    fun children(): List<Child>
    fun create(name: String): String
    fun input(id: String): InputStream
    fun output(id: String): OutputStream
    fun remove(id: String): Boolean
}

private class TreeDirectory(context: Context, private val tree: Uri) : ExportDirectory {
    private val resolver = context.contentResolver
    private val root = DocumentsContract.getTreeDocumentId(tree)
    private fun file(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree,id)
    override fun children(): List<ExportDirectory.Child> {
        val dir = DocumentsContract.buildChildDocumentsUriUsingTree(tree, root)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_SIZE,Document.COLUMN_FLAGS)
        return requireNotNull(resolver.query(dir, columns, null, null, null)) { "此目录无法核对新文件，请更换目录" }.use { cursor ->
            check(!cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "目录仍在加载" }
            buildList {
                while (cursor.moveToNext()) {
                    val flags = cursor.getInt(3)
                    add(ExportDirectory.Child(requireNotNull(cursor.getString(0)),requireNotNull(cursor.getString(1)),
                        if (cursor.isNull(2)) null else cursor.getLong(2),flags and Document.FLAG_SUPPORTS_WRITE != 0,
                        flags and Document.FLAG_SUPPORTS_DELETE != 0))
                }
            }
        }
    }
    override fun create(name: String): String {
        val uri = requireNotNull(DocumentsContract.createDocument(resolver,file(root),"application/zip",name)) { "无法新建资产包" }
        check(uri.authority == tree.authority && DocumentsContract.getTreeDocumentId(uri) == root) { "新文件不在所选目录" }
        return DocumentsContract.getDocumentId(uri)
    }
    override fun input(id: String) = requireNotNull(resolver.openInputStream(file(id))) { "无法回读，请更换目录" }
    override fun output(id: String) = requireNotNull(resolver.openOutputStream(file(id),"w")) { "无法写入，请检查目录权限" }
    override fun remove(id: String) = DocumentsContract.deleteDocument(resolver,file(id))
}

/** The digest and the byte count are both checked after closing the provider stream. */
internal class BookExportDestination(private val dir: ExportDirectory) {
    private suspend fun digest(input: InputStream, limit: Long): String = input.use {
        transferBookBytes(it, object: OutputStream() {
            override fun write(b: Int) = Unit
            override fun write(b: ByteArray, off: Int, len: Int) = Unit
        },limit)
    }

    suspend fun publish(zip: File, name: String, receipt: (String?) -> Unit) {
        val length = zip.length()
        require(length > 0 && zip.isFile) { "导出包为空" }
        val expected = digest(zip.inputStream(), length)
        val old = dir.children()
        check(old.none { it.name.equals(name, true) }) { "目标已存在，旧文件未改动" }
        currentCoroutineContext().ensureActive()
        val id = dir.create(name)
        check(id.isNotBlank() && old.none { it.id == id }) { "提供方返回已有文件，拒绝写入" }
        val new = dir.children().singleOrNull { it.id == id }
        check(new != null && new.name == name && new.size == 0L) { "无法确认新建空文件，拒绝写入，请核对目录" }
        try {
            receipt(id)
            check(new.writable && new.removable) { "目标不支持写入或清理，请更换目录" }
            check(dir.input(id).use { it.read() } == -1) { "新文件已变化，拒绝写入" }
            currentCoroutineContext().ensureActive()
            val sent = dir.output(id).use { output -> zip.inputStream().use { transferBookBytes(it, output, length) } }
            val size = dir.children().singleOrNull { it.id == id && it.name == name }?.size
            check(size == length && sent == expected && digest(dir.input(id),length) == expected) { "写入长度或回读摘要不符" }
            currentCoroutineContext().ensureActive()
            receipt(null)
        } catch (failure: Throwable) {
            val cleaned = runCatching {
                val row = dir.children().singleOrNull { it.id == id }
                if (row != null) check(row.name == name && row.removable && dir.remove(id))
                check(dir.children().none { it.id == id })
                receipt(null)
            }
            if (cleaned.isFailure) {
                if (failure is CancellationException) throw failure
                throw IllegalStateException("本次新建文件清理待确认：$name，未报告导出成功", failure)
            }
            throw failure
        }
    }

    companion object {
        private val lock = Mutex()
        private fun prefs(app: Context) = app.getSharedPreferences("pending_book_export",Context.MODE_PRIVATE)
        fun pending(app: Context) = prefs(app).getString("name",null)
        suspend fun save(app: Context, tree: Uri, zip: File): String = lock.withLock {
            val journal = prefs(app)
            val prior = pending(app)
            val dir = TreeDirectory(app,tree)
            if (prior != null) {
                check(journal.getString("tree",null) == tree.toString()) { "请重新选择上次目录，核对未完成文件：$prior" }
                val id = journal.getString("id",null)
                val row = dir.children().singleOrNull { it.id == id || it.name == prior }
                check(row == null || (row.id == id && row.name == prior && row.size == 0L && row.removable && dir.remove(row.id))) {
                    "请先核对并移走上次未确认的文件：$prior"
                }
                check(dir.children().none { it.name == prior || it.id == id }) { "上次导出清理待核对：$prior" }
                check(journal.edit().clear().commit())
            }
            val name = "legado-book-assets-${UUID.randomUUID()}.zip"
            check(journal.edit().putString("tree",tree.toString()).putString("name",name).commit()) { "无法记录导出操作" }
            BookExportDestination(dir).publish(zip,name) { id ->
                check((if (id == null) journal.edit().clear() else journal.edit().putString("id",id)).commit()) { "无法更新导出凭据" }
            }
            name
        }
    }
}
