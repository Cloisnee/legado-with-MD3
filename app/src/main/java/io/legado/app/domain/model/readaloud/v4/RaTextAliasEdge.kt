package io.legado.app.domain.model.readaloud.v4

/** 两端都是原文中出现的归一称呼。边本身不指定哪一端是人物的独立锚点。 */
internal data class RaTextAliasEdge(val subject: String, val other: String) {
    fun reason() = "$TEXT_ALIAS_PROOF|${subject.length}|$subject$other"

    companion object {
        fun fromReason(reason: String): RaTextAliasEdge? {
            val prefix = "$TEXT_ALIAS_PROOF|"
            if (!reason.startsWith(prefix)) return null
            val payload = reason.removePrefix(prefix)
            val length = payload.substringBefore('|').toIntOrNull() ?: return null
            val names = payload.substringAfter('|', "")
            if (length <= 0 || length >= names.length) return null
            return RaTextAliasEdge(names.substring(0, length), names.substring(length))
        }
    }
}

/** 引文必须另有一处称呼；不能拿客体子串（如「沈七」与「沈七郎」）充当主体。 */
internal fun RaEvidence.quotedSubjects(names: Collection<String>): List<String> {
    val other = RaNameUtils.normalize(objectText)
    if (other.isEmpty()) return emptyList()
    // 新观察的主体只取已由强证门核验过的端点，首锚可仅是自述或引导语。
    val anchor = anchorsMetadata()
    val subject = anchor?.optString("subject")?.let(RaNameUtils::normalize).orEmpty()
    if (subject.isNotBlank() && anchor?.has("kind") == true) {
        return listOf(subject).filter { it != other && it in RaNameUtils.normalizeAll(names) }
    }
    val quote = RaNameUtils.normalize(excerpt)
    val first = quote.indexOf(other)
    if (first < 0) return emptyList()
    val last = quote.lastIndexOf(other)
    val subjects = RaNameUtils.normalizeAll(names).filter { name ->
        name != other && (quote.indexOf(name) in 0..(last - name.length) ||
            quote.lastIndexOf(name) >= first + other.length)
    }
    return subjects.filterNot { name -> subjects.any { it.length > name.length && name in it } }
}


/** Each reachable name records its predecessor and supporting evidence. */
internal fun reachableTextAliases(
    roots: Set<String>,
    proofs: Iterable<Pair<RaTextAliasEdge, String>>,
): Map<String, Pair<String, String>?> {
    val neighbors = HashMap<String, MutableList<Pair<String, String>>>()
    for ((edge, evidenceId) in proofs) {
        neighbors.getOrPut(edge.subject) { ArrayList() }.add(edge.other to evidenceId)
        neighbors.getOrPut(edge.other) { ArrayList() }.add(edge.subject to evidenceId)
    }
    val reachable = roots.associateWithTo(HashMap<String, Pair<String, String>?>()) { null }
    val queue = ArrayDeque(roots)
    while (queue.isNotEmpty()) {
        val name = queue.removeFirst()
        for ((neighbor, evidenceId) in neighbors[name].orEmpty()) {
            if (neighbor in reachable) continue
            reachable[neighbor] = name to evidenceId
            queue.add(neighbor)
        }
    }
    return reachable
}

internal fun RaEvidence.supportsTextAlias(edge: RaTextAliasEdge, ownerId: String): Boolean =
    verified && scope == RaEvidenceScope.MAIN_TEXT && type == RaEvidenceType.ALIAS_EQUAL &&
        subjectLocalId == ownerId && RaNameUtils.normalize(objectText) == edge.other &&
        edge.subject in quotedSubjects(listOf(edge.subject))
