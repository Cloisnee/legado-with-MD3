package io.legado.app.data.repository

import android.app.Application
import android.util.Base64
import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaIdentityEventEntity
import kotlinx.coroutines.NonCancellable
import java.util.UUID
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.domain.gateway.GenericNameClassifier
import io.legado.app.domain.gateway.RoleWords
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.io.File

/** One serialized reader/writer for both optional arrays. Only an absent file means no user entries. */
class WordLibraryRepository(private val app: Application, private val db: AppDatabase) : GenericNameClassifier {
    companion object {
        const val BARE_WORDS_FILE = "bare_words.json"
        const val SPECIAL_WORDS_FILE = "special_words.json"
        private val lock = Mutex()
        // Outside the book namespace: a book export, deletion or replacement cannot move this receipt.
        private const val RECEIPTS = "@local/word-library"

    }
    private val builtin by lazy { RoleWords.builtin(app.assets.open("readaloud/role_words.v1.json").use {
        it.readBytes().decodeToString(throwOnInvalidSequence = true)
    }) }
    private val dir get() = File(TtsDirProvider.baseDir(app),"data")
    private data class ArrayFile(val target: File, val raw: ByteArray?, val words: List<String>) {
        fun unchanged() = if (raw == null) !target.exists() else target.isFile && target.readBytes().contentEquals(raw)
    }
    private fun read(file: File): ArrayFile {
        if (!file.exists()) return ArrayFile(file,null,emptyList())
        val raw = file.readBytes()
        val array = try { Json.parseToJsonElement(raw.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")).jsonArray }
            catch (e: Exception) { throw IllegalArgumentException("${file.name} 损坏，保留原文件",e) }
        val result = linkedMapOf<String,String>()
        for ((i, value) in array.withIndex()) {
            require(value is JsonPrimitive && value.isString && RoleWords.key(value.content).isNotBlank()) { "${file.name} 第${i+1}项不是有效词" }
            val clean = RoleWords.clean(value.content)
            require(!io.legado.app.utils.ChapterLabels.hasPasserbySuffix(clean)) { "${file.name} 第${i+1}项有多重章标" }
            result.putIfAbsent(RoleWords.key(value.content),clean)
        }
        return ArrayFile(file,raw,result.values.toList())
    }
    private fun libraries() = listOf(BARE_WORDS_FILE,SPECIAL_WORDS_FILE).map { read(File(dir,it)) }
    private fun rules(arrays: List<ArrayFile>) = builtin.withUsers(arrays[0].words,arrays[1].words)
    private val journal get() = File(app.filesDir,"role-words.pending")
    internal var onPhase: ((String) -> Unit)? = null

    private fun replace(file: File, bytes: ByteArray, validate: (File) -> Unit) {
        val tmp = File.createTempFile(".role-", ".tmp", file.parentFile)
        try {
            tmp.outputStream().use { it.write(bytes); it.fd.sync() }
            check(tmp.readBytes().contentEquals(bytes)) { "词库暂存校验失败" }
            validate(tmp)
            check(tmp.renameTo(file)) { "词库写入失败，未替换原件" }
        } finally { tmp.delete() }
    }

    // A private before-image and the exact intended bytes survive a process death on either side of COMMIT.
    private suspend fun recover() {
        if (!journal.exists()) return
        val op = Json.parseToJsonElement(journal.readText()).jsonObject
        val file = op.getValue("file").jsonPrimitive.content
        require(file == BARE_WORDS_FILE || file == SPECIAL_WORDS_FILE)
        val target = File(dir, file)
        val id = op.getValue("id").jsonPrimitive.content
        val committed = db.raPlanADao.event(RECEIPTS,id) != null
        val old = op["old"]?.let { Base64.decode(it.jsonPrimitive.content, Base64.NO_WRAP) }
        val next = Base64.decode(op.getValue("next").jsonPrimitive.content, Base64.NO_WRAP)
        fun matches(bytes: ByteArray?) = if (bytes == null) !target.exists() else target.isFile && bytes.contentEquals(target.readBytes())
        val wanted = if (committed) next else old
        val other = if (committed) old else next
        fun verify() = check(matches(other)) { "$file 已外部修改，恢复待核对（${if (committed) "已提交" else "未提交"}）" }
        if (!matches(wanted)) {
            verify()
            if (wanted == null) check(target.delete()) { "词库恢复待确认" } else replace(target,wanted) { verify() }
        }
        check(matches(wanted) && journal.delete()) { "词库恢复待确认" }
        if (committed) db.raPlanADao.deleteEvent(RECEIPTS,id)
    }

    override suspend fun snapshot() = withContext(Dispatchers.IO) { lock.withLock { recover(); rules(libraries()) } }
    override suspend fun isGeneric(name: String) = snapshot().banned(name)

    override suspend fun publishIfCurrent(revision: String, publish: suspend () -> Boolean) = withContext(Dispatchers.IO) {
        lock.withLock {
            recover()
            rules(libraries()).revision == revision && publish()
        }
    }

    suspend fun append(fileName: String, words: List<String>): Int = change(fileName, words, null) {}

    internal suspend fun change(fileName: String?, words: List<String>, expectedRevision: String?,
        write: suspend (RoleWords) -> Unit): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            recover()
            val arrays = libraries()
            val rules = rules(arrays)
            check(expectedRevision == null || rules.revision == expectedRevision) { "词库已变化，请重新预览" }
            val target = fileName?.let { name -> arrays.single { it.target.name == name } }
            val kind = if (fileName == BARE_WORDS_FILE) "bare" else "special"
            val additions = words.map(RoleWords::clean).distinctBy(RoleWords::key).filter { word ->
                val key = RoleWords.key(word)
                require(key.isNotBlank() && !io.legado.app.utils.ChapterLabels.hasPasserbySuffix(word)) { "无效的词条或多重章标" }
                require(arrays.filterNot { it == target }.none { a -> a.words.any { RoleWords.key(it) == key } }) { "两份外挂词库归属冲突，请先确认" }
                rules.exact(key) != kind
            }
            if (additions.isEmpty()) {
                db.withTransaction { write(rules) }
                return@withLock 0
            }
            requireNotNull(target)
            check(dir.isDirectory || dir.mkdirs()) { "无法创建词库目录" }
            val expected = target.words + additions
            val bytes = RaJsonCodec.encode(expected).encodeToByteArray()
            val id = "words_${UUID.randomUUID()}"
            val receipt = buildJsonObject {
                put("id",id); put("file",target.target.name)
                target.raw?.let { put("old",Base64.encodeToString(it,Base64.NO_WRAP)) }
                put("next",Base64.encodeToString(bytes,Base64.NO_WRAP))
            }.toString().encodeToByteArray()
            replace(journal,receipt) { check(!journal.exists()) }
            try {
                replace(target.target,bytes) { tmp ->
                    onPhase?.invoke("staged")
                    check(read(tmp).words == expected && arrays.all { it.unchanged() }) { "词库已被修改，请重新预览" }
                }
                onPhase?.invoke("replaced")
                val applied = arrays.map { if (it === target) ArrayFile(it.target,bytes,expected) else it }
                val next = this@WordLibraryRepository.rules(applied)
                db.withTransaction {
                    write(next)
                    db.raPlanADao.upsertEvent(RaIdentityEventEntity(id,RECEIPTS,"WORD_COMMIT"))
                    onPhase?.invoke("transaction")
                    check(applied.all { it.unchanged() }) { "词库外部修改，恢复待核对" }
                }
                onPhase?.invoke("committed")
            } finally { withContext(NonCancellable) { recover() } }
            additions.size
        }
    }
}
