package io.legado.app.data.repository

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.domain.gateway.GenericNameClassifier
import io.legado.app.help.readaloud.cardfirst.CardTextUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.Normalizer

/**
 * 词库（裸属词 / 特殊词）：不属于朗读分析真源，只是分类辅助；仍使用数据目录下的
 * `bare_words.json` / `special_words.json`（用户可在角色页入库）。
 */
class WordLibraryRepository(private val app: Application) : GenericNameClassifier {

    companion object {
        const val BARE_WORDS_FILE = "bare_words.json"
        const val SPECIAL_WORDS_FILE = "special_words.json"

        /** 裸属词（脚本 BARE_CLASS_WORDS 原样迁入）。 */
        private val BARE_WORDS = io.legado.app.domain.model.readaloud.v4.RaNameUtils.bareClassNames    }

    private fun dataDir(): File = File(TtsDirProvider.baseDir(app), "data").apply { mkdirs() }

    private fun loadExtra(fileName: String): Set<String> = runCatching {
        val file = File(dataDir(), fileName)
        if (!file.exists()) return@runCatching emptySet<String>()
        val arr = JSONArray(file.readText().removePrefix("\uFEFF"))
        (0 until arr.length())
            .map { arr.optString(it).trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }.getOrDefault(emptySet())

    private data class CachedWords(val stamp: Long, val words: Set<String>)

    @Volatile
    private var bareCache: CachedWords? = null

    private fun bareExtra(): Set<String> {
        val fileName = BARE_WORDS_FILE
        val file = File(dataDir(), fileName)
        if (!file.exists()) return emptySet()
        val stamp = file.lastModified()
        bareCache?.takeIf { it.stamp == stamp }?.let { return it.words }
        val words = loadExtra(fileName)
        bareCache = CachedWords(stamp, words)
        return words
    }

    override suspend fun isGeneric(name: String): Boolean = withContext(Dispatchers.IO) {
        val normalized = normalizeWord(CardTextUtils.genericBaseName(name))
        normalized.length > 1 && (normalized in BARE_WORDS || normalized in bareExtra())
    }

    suspend fun append(fileName: String, words: List<String>): Int = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(dataDir(), fileName)
            val lib = runCatching { JSONArray(file.readText().removePrefix("\uFEFF")) }
                .getOrDefault(JSONArray())
            val existing = LinkedHashSet<String>()
            for (i in 0 until lib.length()) {
                lib.optString(i).trim().takeIf { it.isNotEmpty() }?.let(existing::add)
            }
            var added = 0
            words.forEach { word ->
                val value = word.trim()
                if (value.isNotEmpty() && existing.add(value)) added++
            }
            if (added > 0) {
                file.parentFile?.mkdirs()
                file.writeText(JSONArray(existing.toList()).toString())
                if (fileName == BARE_WORDS_FILE) bareCache = null
            }
            added
        }.getOrDefault(0)
    }

    private fun normalizeWord(raw: String): String =
        Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
            .replace(Regex("\\s+"), "")
            .lowercase()
}
