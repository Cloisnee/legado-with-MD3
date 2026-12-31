package io.legado.app.data.repository

import io.legado.app.domain.model.readaloud.cards.CardDocument
import kotlinx.serialization.json.*

/** Compare what the next chapter consumes rather than UUIDs or the order in which Room read the rows. */
internal object PublicationDelta {
    private fun semanticValue(value: JsonElement?): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map(::semanticValue))
        is JsonObject -> JsonObject(value.filterKeys { it !in setOf("ownerId", "firstAppearanceProof") }
            .mapValues { semanticValue(it.value) }.toSortedMap())
        else -> value ?: JsonNull
    }

    fun semantic(json: String) = PublicationProof("document").apply {
        add(semanticValue(RaJsonCodec.json.parseToJsonElement(json)).toString())
    }.finish()

    fun changedEnds(old: String, new: String): Set<String> {
        fun pairs(json: String) = RaJsonCodec.decode<Map<String, List<List<String>>>>(json)
            .flatMap { (kind, edges) -> edges.map { kind to it } }.toSet()
        val a = pairs(old)
        val b = pairs(new)
        return ((a - b) + (b - a)).flatMap { it.second }.toSet()
    }

    /** Old and new are the original parent and child. A later chapter cannot undo a new prefix by copying its old parent. */
    fun replay(prefix: CardDocument, old: CardDocument, new: CardDocument): CardDocument {
        fun tree(doc: CardDocument) = RaJsonCodec.json.parseToJsonElement(RaJsonCodec.encode(doc))
        fun merge(current: JsonElement?, prior: JsonElement?, child: JsonElement?): JsonElement? {
            if (semanticValue(prior) == semanticValue(child)) return current
            if (semanticValue(prior) == semanticValue(current)) return child
            if (current is JsonObject && prior is JsonObject && child is JsonObject && "refs" !in child) {
                return buildJsonObject {
                    for (key in current.keys + child.keys + prior.keys) {
                        merge(current[key], prior[key], child[key])?.let { put(key, it) }
                    }
                }
            }
            if (current is JsonArray && prior is JsonArray && child is JsonArray) {
                val known = (prior + current).mapTo(hashSetOf(), ::semanticValue)
                return JsonArray(current + child.filter { known.add(semanticValue(it)) })
            }
            return current
        }
        val merged = merge(tree(prefix), tree(old), tree(new)) ?: error("人物增量缺失")
        return RaJsonCodec.decode<CardDocument>(merged.toString()).copy(chapterPresence = new.chapterPresence)
    }
}
