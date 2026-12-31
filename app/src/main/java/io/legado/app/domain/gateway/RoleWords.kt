package io.legado.app.domain.gateway

import io.legado.app.utils.ChapterLabels
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlinx.serialization.json.*

/** Main spelling, lookup key and chapter-qualified presentation deliberately never alias one another. */
data class AppearanceAnchor(val index: Int, val label: String, val proof: String = "")

data class RoleDecision(
    val name: String, val keys: List<String>, val hit: String?, val kind: String, val type: String,
    val origin: String, val anchor: AppearanceAnchor?, val revision: String,
) {
    val display: String get() = if (type == "路人" && anchor != null) ChapterLabels.passerbyName(name, anchor.label) else name
    val audit: String get() = buildJsonObject {
        put("origin", origin); put("key", RoleWords.key(name)); put("hit", hit.orEmpty()); put("type", type)
        put("numbered", keys.size == 2); put("revision", revision)
    }.toString()
}

class RoleWords private constructor(
    private val entries: Map<String,String>, private val user: Map<String,String>, val revision: String,
) : GenericNameClassifier {
    companion object {
        val empty = RoleWords(emptyMap(), emptyMap(), "empty")
        fun clean(raw: String) = ChapterLabels.stripPasserbySuffix(raw.trim()).trim()
        fun key(raw: String) = normalized(clean(raw))
        private fun normalized(name: String) = Normalizer.normalize(name, Normalizer.Form.NFKC)
            .filterNot { it.isWhitespace() || Character.isSpaceChar(it) || it == '\u0085' }.lowercase(Locale.ROOT)
        private fun digest(vararg parts: String): String {
            val hash = MessageDigest.getInstance("SHA-256")
            for (part in parts) {
                val bytes = part.encodeToByteArray()
                for (n in 3 downTo 0) hash.update((bytes.size ushr (8*n)).toByte())
                hash.update(bytes)
            }
            return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        }
        fun builtin(text: String): RoleWords {
            val root = Json.parseToJsonElement(text).jsonObject
            require(root.keys == setOf("version","numberable","bare","special","aliasOnly") &&
                root.getValue("version").jsonPrimitive.int == 1 && root.getValue("numberable").jsonArray == JsonArray(listOf(JsonPrimitive("bare"))))
            val result = mutableMapOf<String,String>()
            for ((kind, total) in mapOf("bare" to 2080, "special" to 100, "aliasOnly" to 293)) {
                val before = result.size
                for (group in root.getValue(kind).jsonObject.values) for (word in group.jsonArray) {
                    require(word.jsonPrimitive.isString)
                    val k = key(word.jsonPrimitive.content)
                    require(k.isNotEmpty() && result.put(k,kind) == null) { "内置词条为空或重复" }
                }
                require(result.size - before == total) { "内置词库数量不符：$kind" }
            }
            return RoleWords(result, emptyMap(), digest("role-v1", text))
        }
        private fun ascii(c: Char) = c in 'a'..'z' || c in '0'..'9'
        private fun numbered(k: String): String? {
            if (k.length < 2) return null
            val suffix = k.last()
            val n = when (suffix) {
                in 'a'..'z', in "甲乙丙丁" -> 1
                in '0'..'9' -> {
                    val digits = k.takeLastWhile { it in '0'..'9' }
                    if (digits.length > 3 || digits.first() == '0') return null
                    digits.length
                }
                else -> return null
            }
            return k.dropLast(n).takeIf { it.isNotEmpty() && !ascii(it.last()) }
        }
    }

    internal fun without(keys: Collection<String>) = RoleWords(entries - keys.map(::key).toSet(), user, digest(revision,*keys.sorted().toTypedArray()))
    fun withUsers(bare: Collection<String>, special: Collection<String>): RoleWords {
        val extra = sortedMapOf<String,String>()
        for ((kind, raw) in listOf("bare" to bare,"special" to special)) for (value in raw) {
            val key = key(value)
            require(key.isNotBlank()) { "空词条" }
            extra[key] = if (key in extra && extra[key] != kind) "conflict" else kind
        }
        return RoleWords(entries, extra, digest(revision, *extra.flatMap { listOf(it.key,it.value) }.toTypedArray()))
    }

    internal fun plus(key: String, kind: String): RoleWords {
        require(user[key] == null || user[key] == kind) { "两份外挂词库归属冲突，请先确认" }
        val all = user + (key to kind)
        return withUsers(all.filterValues { it != "special" }.keys,all.filterValues { it != "bare" }.keys)
    }

    fun exact(k: String): String? = user[k] ?: entries[k]
    fun decide(input: String, model: String, manual: String? = null, prior: AppearanceAnchor? = null,
        witnessed: AppearanceAnchor? = null): RoleDecision {
        val name = clean(input)
        val anchor = when {
            prior == null -> witnessed
            witnessed != null && witnessed.index < prior.index -> witnessed
            else -> prior
        }
        if (manual != null) {
            require(manual in setOf("路人","特殊","核心"))
            return RoleDecision(name, emptyList(), null, "none", manual, "MANUAL", anchor, revision)
        }
        val full = normalized(name)
        val attempts = mutableListOf(full)
        var kind = exact(full)
        if (kind == null) numbered(full)?.let { base ->
            attempts += base
            if (exact(base) == "bare") kind = "bare"
        }
        val hit = attempts.last().takeIf { kind != null && kind != "conflict" }
        val fallback = model.takeIf { it in setOf("路人","特殊","核心") }
        val role = when (kind) { "bare" -> "路人"; "special" -> "特殊"; else -> fallback ?: "核心" }
        val origin = when {
            kind !in setOf("bare","special") -> if (fallback != null) "MODEL" else "DEFAULT"
            hit in user -> "USER_WORD"
            else -> "BUILTIN"
        }
        return RoleDecision(name, attempts, hit, if (hit == null) "none" else requireNotNull(kind), role, origin, anchor, revision)
    }
    fun banned(name: String) = decide(name, "").hit != null || exact(key(name)) == "conflict"
    override suspend fun isGeneric(name: String) = banned(name)
    override suspend fun snapshot() = this
}
