package io.legado.app.data.repository

import android.app.Application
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
class WordLibraryRepository(private val app: Application) : GenericNameClassifier {
    companion object {
        const val BARE_WORDS_FILE = "bare_words.json"
        const val SPECIAL_WORDS_FILE = "special_words.json"
        private val lock = Mutex()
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
            result.putIfAbsent(RoleWords.key(value.content),RoleWords.clean(value.content))
        }
        return ArrayFile(file,raw,result.values.toList())
    }
    private fun libraries() = listOf(BARE_WORDS_FILE,SPECIAL_WORDS_FILE).map { read(File(dir,it)) }
    private fun rules(arrays: List<ArrayFile>) = builtin.withUsers(arrays[0].words,arrays[1].words)
    override suspend fun snapshot() = withContext(Dispatchers.IO) { lock.withLock { rules(libraries()) } }
    override suspend fun isGeneric(name: String) = snapshot().banned(name)

    suspend fun append(fileName: String, words: List<String>): Int = withContext(Dispatchers.IO) {
        lock.withLock {
            val arrays = libraries()
            val rules = rules(arrays)
            val target = arrays.single { it.target.name == fileName }
            val kind = if (fileName == BARE_WORDS_FILE) "bare" else "special"
            val additions = words.map(RoleWords::clean).distinctBy(RoleWords::key).filter { word ->
                val key = RoleWords.key(word)
                require(key.isNotBlank() && !io.legado.app.utils.ChapterLabels.hasPasserbySuffix(word)) { "无效的词条或多重章标" }
                require(arrays.filterNot { it == target }.none { a -> a.words.any { RoleWords.key(it) == key } }) { "两份外挂词库归属冲突，请先确认" }
                rules.exact(key) != kind
            }
            if (additions.isEmpty()) return@withLock 0
            check(dir.isDirectory || dir.mkdirs()) { "无法创建词库目录" }
            val expected = target.words + additions
            val tmp = File.createTempFile(".role-", ".tmp", dir)
            try {
                val bytes = RaJsonCodec.encode(expected).encodeToByteArray()
                tmp.outputStream().use { it.write(bytes); it.fd.sync() }
                check(read(tmp).words == expected && arrays.all { it.unchanged() }) { "词库已被修改，请重新预览" }
                check(tmp.renameTo(target.target)) { "词库写入失败，未替换原件" }
                additions.size
            } finally { tmp.delete() }
        }
    }
}
