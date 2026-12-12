package io.legado.app.domain.model.readaloud.cards

import java.text.Normalizer
import java.util.Locale

/** Alias display/storage projection: exact normalized main-name matches only. */
object CardAliasProjection {
    fun normalize(value: String): String = Normalizer.normalize(value.trim(), Normalizer.Form.NFKC)
        .replace(Regex("\\s+"), " ")
        .lowercase(Locale.ROOT)

    fun visible(mainName: String, aliases: Iterable<String>): List<String> {
        val main = normalize(mainName)
        val seen = LinkedHashSet<String>()
        return aliases.map { it.trim() }
            .filter { it.isNotEmpty() && normalize(it) != main && seen.add(normalize(it)) }
    }
}
