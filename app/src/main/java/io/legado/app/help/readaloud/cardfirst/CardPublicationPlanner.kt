package io.legado.app.help.readaloud.cardfirst

import io.legado.app.domain.gateway.RoleWords

import io.legado.app.domain.model.readaloud.cards.BaseUpdates
import io.legado.app.domain.model.readaloud.cards.CardBase
import io.legado.app.domain.model.readaloud.cards.CardDetails
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardEvent
import io.legado.app.domain.model.readaloud.cards.CardExtraction
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.domain.model.readaloud.cards.CardIds
import io.legado.app.domain.model.readaloud.cards.CardRef
import io.legado.app.domain.model.readaloud.cards.CardRelation
import io.legado.app.domain.model.readaloud.cards.CardRevision
import io.legado.app.domain.model.readaloud.cards.CardText
import io.legado.app.domain.model.readaloud.cards.DetailUpdates
import io.legado.app.domain.model.readaloud.cards.FactUpdate
import io.legado.app.domain.model.readaloud.cards.ExtractionDetails
import io.legado.app.domain.model.readaloud.cards.ExtractionFact
import io.legado.app.domain.model.readaloud.cards.MatchDecision
import io.legado.app.domain.model.readaloud.cards.NewCard
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import io.legado.app.domain.model.readaloud.cards.ChapterPresence
import io.legado.app.domain.model.readaloud.cards.AppearanceEvidence
import java.util.UUID

data class PlannedCard(
    val internalId: String,
    val cardId: String,
    val document: CardDocument,
    val isNew: Boolean,
    val tempId: String? = null,
    val changeOp: String,
    val changeReason: String = "",
    val changeRefs: List<CardRef> = emptyList(),
)

data class PlannedLink(
    val lowInternalId: String,
    val highInternalId: String,
    val reason: String,
    val refs: List<CardRef> = emptyList(),
    val sourceChapter: Int,
)

data class PlannedRedirect(
    val fromInternalId: String,
    val toInternalId: String,
    val reason: String,
    val sourceChapter: Int,
)

data class UserOverrideSnapshot(
    val fieldKey: String,
    val value: String,
    val deleted: Boolean,
    val locked: Boolean,
    val revision: Long,
)

data class CardUserConstraint(
    val internalId: String,
    val cardId: String,
    val expectedCardRevision: Long,
    val overrides: List<UserOverrideSnapshot>,
    val voiceTag: String?,
    val voiceRevision: Long?,
    val voiceLocked: Boolean,
    val lockedValues: Map<String, String>,
    val cannotMergeWith: Set<String>,
    val lockedAliases: List<String> = emptyList(),
    val deletedAliases: Set<String> = emptySet(),
)

data class CardPublicationPlan(
    val cards: List<PlannedCard>,
    val links: List<PlannedLink>,
    val removedLinkPairs: List<Pair<String, String>> = emptyList(),
    val redirects: List<PlannedRedirect>,
    val chapterInternalIds: List<String>,
    val tempMappings: List<TempMapping>,
    val warnings: List<String> = emptyList(),
    val userConstraints: List<CardUserConstraint> = emptyList(),
)

/**
 * S1/S2 结果 → 一次事务的发布计划：
 * - 分配单调正式号；临时引用全部替换为内部 UUID；
 * - C 折叠到既有卡；S1 mergeInto 生成 redirect；
 * - 双向关联去重、自关联剔除；voiceFrom/redirect 环在发布前拒绝；
 * - 不写未出现的卡进本章名册。
 */
class CardPublicationPlanner(
    private val bookKey: String,
    private val sourceKey: String,
    private val chapterIndex: Int,
    private val contentHash: String,
    private val chapterLabel: String,
    private val owner: String = "",
    private val words: RoleWords = RoleWords.empty,
) {

    private fun refs(ev: List<Int>): List<CardRef> = ev.map { number ->
        CardRef(
            bookKey = bookKey,
            sourceKey = sourceKey,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            sliceNo = number,
            ownerId = owner,
        )
    }

    fun plan(
        extraction: CardExtraction,
        decisions: Map<String, MatchDecision>,
        historyByOfficial: Map<String, CardHistoryView>,
        historyByInternal: Map<String, CardHistoryView>,
        nextCardNumber: Int,
        requestKey: String,
        userConstraints: List<CardUserConstraint> = emptyList(),
        previousMappings: Map<String, TempMapping> = emptyMap(),
    ): CardPublicationPlan {
        if (owner.isBlank()) return CardPublicationPlanner(bookKey, sourceKey, chapterIndex, contentHash, chapterLabel,
            requestKey.also { require(it.isNotBlank()) }, words).plan(extraction, decisions, historyByOfficial, historyByInternal,
            nextCardNumber, requestKey, userConstraints, previousMappings)
        val decisions = DisguiseGuard.resolve(extraction, decisions, historyByOfficial)
        val warnings = ArrayList<String>()
        val tempInternal = HashMap<String, String>()
        val tempCardId = HashMap<String, String>()
        var number = nextCardNumber
        val officialToInternal = HashMap<String, String>()
        historyByOfficial.forEach { (official, view) -> officialToInternal[official] = view.internalId }
        fun resolveId(id: String?): String? {
            if (id == null) return null
            return officialToInternal[id]
        }

        val chapterInternal = LinkedHashSet<String>()
        val docs = LinkedHashMap<String, CardDocument>()
        val plannedCards = ArrayList<PlannedCard>()
        val tempMappings = ArrayList<TempMapping>()

        // 1) 先分配正式号：后续修订/新卡里的临时引用都能立即解析
        extraction.newCards.forEach { card ->
            val decision = decisions[card.tempId]
            val targetId = decision?.targetId
            if (decision?.decision == "C" && targetId != null) {
                val target = historyByOfficial[targetId]
                    ?: throw CardContractException("results.${card.tempId}", "C 目标不存在：$targetId")
                officialToInternal[card.tempId] = target.internalId
                tempInternal[card.tempId] = target.internalId
                tempCardId[card.tempId] = target.cardId
                chapterInternal.add(target.internalId)
                if (docs[target.internalId] == null) {
                    docs[target.internalId] = target.document
                    plannedCards.add(
                        PlannedCard(
                            internalId = target.internalId,
                            cardId = target.cardId,
                            document = target.document,
                            isNew = false,
                            changeOp = "",
                            changeReason = decision.reason,
                        ),
                    )
                }
                tempMappings.add(
                    TempMapping(card.tempId, target.internalId, target.cardId, "C", target.internalId),
                )
            } else {
                val previous = previousMappings[card.tempId]?.takeIf { mapping ->
                    mapping.decision != "C" && mapping.internalId !in tempInternal.values &&
                        extraction.revisions.none { it.id == mapping.cardId }
                }
                val internal = previous?.internalId ?: UUID.randomUUID().toString()
                val cardId = previous?.cardId ?: CardIds.official(number++)
                officialToInternal[card.tempId] = internal
                tempInternal[card.tempId] = internal
                tempCardId[card.tempId] = cardId
                tempMappings.add(
                    TempMapping(card.tempId, internal, cardId, decision?.decision ?: "A"),
                )
            }
        }

        // 2) 历史修订落到文档（未合并前）
        extraction.revisions.forEach { raw ->
            // 文档和变更记录共用过滤结果，避免被拦的缺席文案或证据从审计旁路写回。
            val revision = raw.copy(
                event = raw.event?.takeUnless {
                    it.text.isBlank() || CardExtractionContract.isAbsentChapterText(it.text)
                },
                summary = raw.summary?.takeIf { ChapterEvidence.staticSummary(it.text, listOfNotNull(historyByOfficial[raw.id]?.displayName)) },
            )
            val history = historyByOfficial[revision.id]
                ?: throw CardContractException("revisions.${revision.id}", "历史卡不存在")
            val updated = applyRevision(history.document, revision, ::resolveId)
            val protected = userConstraints.firstOrNull { it.internalId == history.internalId }
                ?.let { preserveUserLocks(history.document, updated, it) } ?: updated
            docs[history.internalId] = protected
            chapterInternal.add(history.internalId)
            plannedCards.add(
                PlannedCard(
                    internalId = history.internalId,
                    cardId = history.cardId,
                    document = protected,
                    isNew = false,
                    changeOp = "",
                    changeReason = revision.event?.text ?: revision.summary?.text.orEmpty(),
                    changeRefs = refs(revision.event?.ev.orEmpty() + revision.summary?.ev.orEmpty()),
                ),
            )
        }
        // 合并目标即使没有修订也进入本章名册（S1 mergeInto 的存活卡）
        extraction.revisions.forEach { revision ->
            revision.mergeInto?.let { merge ->
                historyByOfficial[merge.id]?.let { survivor ->
                    if (docs[survivor.internalId] == null) {
                        docs[survivor.internalId] = survivor.document
                        chapterInternal.add(survivor.internalId)
                        plannedCards.add(
                            PlannedCard(
                                internalId = survivor.internalId,
                                cardId = survivor.cardId,
                                document = survivor.document,
                                isNew = false,
                                changeOp = "",
                                changeReason = merge.reason,
                                changeRefs = refs(merge.ev),
                            ),
                        )
                    }
                }
            }
        }

        // 3) 新卡文档
        extraction.newCards.forEach { card ->
            val decision = decisions[card.tempId]
            if (decision?.decision == "C" && decision.targetId != null) return@forEach
            val internal = tempInternal[card.tempId] ?: return@forEach
            val cardId = tempCardId[card.tempId] ?: return@forEach
            val finalName = decision?.linkedLabel.orEmpty().ifBlank { card.base.name.value }
            val inheritedVoice = if (decision?.decision == "B" && decision.targetId != null && card.voiceFrom == null &&
                carriesBodyVoice(finalName)
            ) decision.targetId else null
            val voiceFromId = card.voiceFrom?.takeIf { it.isNotBlank() } ?: inheritedVoice
            val document = newDocument(
                card = card,
                labelOverride = decision?.linkedLabel.orEmpty(),
                voiceFromInternal = resolveId(voiceFromId),
                resolve = ::resolveId,
            )
            docs[internal] = document
            chapterInternal.add(internal)
            plannedCards.add(
                PlannedCard(
                    internalId = internal,
                    cardId = cardId,
                    document = document,
                    isNew = true,
                    tempId = card.tempId,
                    changeOp = "CREATE",
                    changeReason = card.summary.text,
                    changeRefs = refs(card.summary.ev),
                ),
            )
        }

        // C 只保留历史基础；临时卡本章事实、关系、事件和综述仍增量并入。
        extraction.newCards.forEach { card ->
            val decision = decisions[card.tempId] ?: return@forEach
            if (decision.decision != "C") return@forEach
            val internal = tempInternal.getValue(card.tempId)
            val original = docs.getValue(internal)
            val incoming = newDocument(card, "", null, ::resolveId)
            var mergedDetails = original.details
            incoming.details.fields().forEach { (field, facts) ->
                val combined = mergeFactLists(mergedDetails.fields()[field].orEmpty(), facts)
                mergedDetails = withField(mergedDetails, field, combined)
            }
            val mergedSummary = mergeSummary(original.summary, incoming.summary)
            val incomingImage = incoming.portraitDesign.takeIf { value ->
                value.isNotBlank() && CardDesign.validPortrait(value, original.base.bodyForm.value == "非人形").isNotBlank() &&
                    incoming.details.appearance.any { fact -> fact.refs.isNotEmpty() }
            }
            val betterImage = original.portraitSource != CardDesign.USER && incomingImage != null &&
                (original.portraitDesign.isBlank() || original.portraitSource.isBlank() || original.portraitSource == CardDesign.FALLBACK ||
                    incoming.details.appearance.any { fact -> fact.refs.isNotEmpty() && original.details.appearance.none { it.value == fact.value } })
            val mergedUnprotected = original.copy(
                details = mergedDetails,
                relations = (original.relations + incoming.relations)
                    .distinctBy { Triple(it.targetId, it.targetName, it.relation) },
                events = (original.events + incoming.events).distinctBy { it.chapterIndex to it.text },
                summary = mergedSummary,
                voiceDesign = original.voiceDesign.ifBlank { incoming.voiceDesign },
                portraitDesign = if (betterImage) incomingImage.orEmpty() else original.portraitDesign,
                portraitSource = if (betterImage) CardDesign.MODEL else original.portraitSource,
            )
            val merged = userConstraints.firstOrNull { it.internalId == internal }
                ?.let { preserveUserLocks(original, mergedUnprotected, it) } ?: mergedUnprotected
            docs[internal] = merged
            plannedCards.replaceAll { planned ->
                if (planned.internalId == internal) planned.copy(document = merged) else planned
            }
        }

        // 4) 合并重定向
        val redirects = ArrayList<PlannedRedirect>()
        val mergedTo = LinkedHashMap<String, String>()
        extraction.revisions.forEach { revision ->
            val merge = revision.mergeInto ?: return@forEach
            val from = historyByOfficial[revision.id]?.internalId ?: return@forEach
            val to = historyByOfficial[merge.id]?.internalId ?: return@forEach
            if (from == to) throw CardContractException("revisions.${revision.id}.mergeInto", "自合并")
            val sourceConstraint = userConstraints.firstOrNull { it.internalId == from }
            val targetConstraint = userConstraints.firstOrNull { it.internalId == to }
            val sourceView = historyByOfficial[revision.id]
                ?: throw CardContractException("revisions.${revision.id}.mergeInto", "合并源卡不存在")
            val targetView = historyByOfficial[merge.id]
                ?: throw CardContractException("revisions.${revision.id}.mergeInto", "合并目标卡不存在")
            val explicitDifferent = merge.id in sourceConstraint?.cannotMergeWith.orEmpty() ||
                revision.id in targetConstraint?.cannotMergeWith.orEmpty()
            val lockedFieldConflict = listOf("name", "roleType", "gender", "age", "bodyForm").any { field ->
                val sourceValue = sourceConstraint?.lockedValues?.get(field)
                    ?: sourceView.document.base.valueFor(field)
                val targetValue = targetConstraint?.lockedValues?.get(field)
                    ?: targetView.document.base.valueFor(field)
                (sourceConstraint?.lockedValues?.containsKey(field) == true ||
                    targetConstraint?.lockedValues?.containsKey(field) == true) && sourceValue != targetValue
            }
            val lockedVoiceConflict = (sourceConstraint?.voiceLocked == true || targetConstraint?.voiceLocked == true) &&
                sourceConstraint?.voiceTag != targetConstraint?.voiceTag
            if (explicitDifferent || lockedFieldConflict || lockedVoiceConflict) {
                throw CardContractException("revisions.${revision.id}.mergeInto", "用户锁定/不同人约束与合并冲突，保留两张卡")
            }
            mergedTo[from] = to
            redirects.add(PlannedRedirect(from, to, merge.reason, chapterIndex))
        }
        fun resolveMerged(id: String): String {
            var cursor = id
            val seen = LinkedHashSet<String>()
            while (true) {
                if (!seen.add(cursor)) throw CardContractException("redirects", "合并环：${seen.joinToString("→")}")
                cursor = mergedTo[cursor] ?: return cursor
            }
        }
        if (mergedTo.isNotEmpty()) {
            chapterInternal.removeIf { it in mergedTo }
            docs.keys.removeIf { it in mergedTo }
            plannedCards.removeIf { it.internalId in mergedTo }
            chapterInternal.addAll(mergedTo.values.map(::resolveMerged))
        }
        // 所有文档与关系统一跟随重定向
        val redirectedDocs = LinkedHashMap<String, CardDocument>()
        docs.forEach { (id, document) -> redirectedDocs[id] = redirectDocument(document, ::resolveMerged) }
        docs.clear()
        docs.putAll(redirectedDocs)
        plannedCards.forEachIndexed { index, planned ->
            plannedCards[index] = planned.copy(document = redirectDocument(planned.document, ::resolveMerged))
        }

        // 5) 关联边（S1 + S2 B）
        val links = LinkedHashMap<String, PlannedLink>()
        val removedLinks = LinkedHashMap<String, Pair<String, String>>()
        fun addLink(leftInternal: String?, rightInternal: String?, reason: String, refs: List<CardRef>) {
            if (leftInternal == null || rightInternal == null) return
            val left = resolveMerged(leftInternal)
            val right = resolveMerged(rightInternal)
            if (left == right) return
            val low = minOf(left, right)
            val high = maxOf(left, right)
            val key = "$low|$high"
            val existing = links[key]
            if (existing == null) {
                links[key] = PlannedLink(low, high, reason, refs, chapterIndex)
            } else if (existing.reason.isBlank() && reason.isNotBlank()) {
                links[key] = existing.copy(reason = reason, refs = refs)
            }
        }
        extraction.newCards.forEach { card ->
            val selfInternal = tempInternal[card.tempId] ?: return@forEach
            card.linkedCards.forEach { link ->
                addLink(selfInternal, resolveId(link.id), link.reason, refs(link.ev))
            }
        }
        extraction.revisions.forEach { revision ->
            val selfInternal = historyByOfficial[revision.id]?.internalId ?: return@forEach
            revision.linkedCardAdds.forEach { link ->
                addLink(selfInternal, resolveId(link.id), link.reason, refs(link.ev))
            }
            revision.linkedCardRemoves.forEach { link ->
                val target = resolveId(link.id) ?: return@forEach
                val low = minOf(selfInternal, target)
                val high = maxOf(selfInternal, target)
                links.remove("$low|$high")
                removedLinks["$low|$high"] = low to high
            }
        }
        extraction.newCards.forEach { card ->
            val decision = decisions[card.tempId]
            if (decision?.decision == "B" && decision.targetId != null) {
                val selfInternal = tempInternal[card.tempId] ?: return@forEach
                val target = historyByOfficial[decision.targetId]?.internalId ?: return@forEach
                addLink(selfInternal, target, decision.reason, emptyList())
            }
        }

        // 5.5) 同名互连兜底：只为明确不同年龄段的无括号同体卡标注退场阶段。
        val newIds = plannedCards.filter { it.isNew }.mapTo(HashSet()) { it.internalId }
        val lockedNameIds = userConstraints.filter { "name" in it.lockedValues }.mapTo(HashSet()) { it.internalId }
        fun ageRank(age: String): Int = listOf("幼年", "少年", "青年", "中年", "老年").indexOf(age)
        links.values.forEach { link ->
            val leftId = link.lowInternalId
            val rightId = link.highInternalId
            if (leftId in mergedTo || rightId in mergedTo) return@forEach
            val leftDoc = docs[leftId] ?: historyByInternal[leftId]?.document ?: return@forEach
            val rightDoc = docs[rightId] ?: historyByInternal[rightId]?.document ?: return@forEach
            val leftName = leftDoc.base.name.value
            val rightName = rightDoc.base.name.value
            val leftAge = leftDoc.base.age.value
            val rightAge = rightDoc.base.age.value
            val validAges = setOf("幼年", "少年", "青年", "中年", "老年")
            if (leftDoc.base.roleType.value == "路人" || rightDoc.base.roleType.value == "路人" ||
                leftName.isBlank() || leftName != rightName ||
                listOf('(', ')', '（', '）').any { it in leftName || it in rightName } ||
                leftAge == rightAge || leftAge !in validAges || rightAge !in validAges
            ) return@forEach
            val olderId = when {
                leftId in historyByInternal && leftId !in newIds && rightId in newIds -> leftId
                rightId in historyByInternal && rightId !in newIds && leftId in newIds -> rightId
                ageRank(leftAge) < ageRank(rightAge) -> leftId
                ageRank(rightAge) < ageRank(leftAge) -> rightId
                else -> leftId
            }
            val otherId = if (olderId == leftId) rightId else leftId
            val retiredId = when {
                olderId !in lockedNameIds -> olderId
                otherId !in lockedNameIds -> otherId
                else -> return@forEach
            }
            val retiredDoc = if (retiredId == leftId) leftDoc else rightDoc
            val stageName = "${retiredDoc.base.name.value}(${retiredDoc.base.age.value})"
            val changed = retiredDoc.copy(base = retiredDoc.base.copy(
                name = retiredDoc.base.name.copy(value = stageName),
                aliases = retiredDoc.base.aliases.filterNot {
                    CardAliasProjection.normalize(it.value) == CardAliasProjection.normalize(stageName)
                },
            ))
            docs[retiredId] = changed
            chapterInternal.add(retiredId)
            val plannedIndex = plannedCards.indexOfFirst { it.internalId == retiredId }
            if (plannedIndex >= 0) plannedCards[plannedIndex] = plannedCards[plannedIndex].copy(document = changed)
            else {
                val history = historyByInternal[retiredId] ?: return@forEach
                plannedCards.add(PlannedCard(
                    internalId = history.internalId,
                    cardId = history.cardId,
                    document = changed,
                    isNew = false,
                    changeOp = "",
                    changeReason = "同名互连年龄阶段兜底",
                ))
            }
        }

        // 6) voiceFrom 全量环检测（含历史文档与本次写入值）
        val voiceEdges = HashMap<String, String>()
        historyByInternal.forEach { (internal, view) ->
            view.document.voiceFrom?.let { voiceEdges[internal] = it }
        }
        docs.forEach { (internal, document) ->
            voiceEdges.remove(internal)
            document.voiceFrom?.let { voiceEdges[internal] = it }
        }
        voiceEdges.forEach { (start, _) ->
            var cursor = start
            val seen = LinkedHashSet<String>()
            while (true) {
                if (!seen.add(cursor)) {
                    throw CardContractException("voiceFrom", "借声环：${seen.joinToString("→")}")
                }
                cursor = voiceEdges[cursor] ?: break
            }
        }

        // 7) 计划卡文档二次收口（别名去主名、自关联剔除）
        val filled = plannedCards.toMutableList()
        chapterInternal.forEach { internal ->
            if (filled.none { it.internalId == internal }) {
                historyByInternal[internal]?.let { view ->
                    filled.add(
                        PlannedCard(
                            internalId = view.internalId,
                            cardId = view.cardId,
                            document = redirectDocument(view.document, ::resolveMerged),
                            isNew = false,
                            changeOp = "",
                        ),
                    )
                }
            }
        }
        // Only this batch contributes evidence. C, redirects and revision can converge on one identity.
        val appearances = mutableMapOf<String, MutableList<AppearanceEvidence>>()
        fun register(id: String?, ev: List<AppearanceEvidence>) {
            if (id != null) appearances.getOrPut(resolveMerged(id)) { mutableListOf() }.addAll(ev)
        }
        extraction.revisions.forEach { register(resolveId(it.id), it.appearanceEv) }
        extraction.newCards.forEach { register(tempInternal[it.tempId], it.appearanceEv) }
        val guards = userConstraints.associateBy { it.internalId }
        val finalized = filled.filterNot { it.internalId in mergedTo }.groupBy { it.internalId }.map { (id, group) ->
            val planned = group.last()
            val previous = historyByInternal[id]
            val evidence = appearances[id].orEmpty().distinct().groupBy { Triple(it.kind, it.reason, it.slices.isEmpty()) }.map { (key, hits) ->
                ChapterPresence(key.first, "S1", refs(hits.flatMap { it.slices }.distinct()), key.second)
            }
            val normalized = normalizeDocument(docs[id] ?: planned.document, ::resolveMerged)
            val witness = if (evidence.any { it.kind == "出场" && it.refs.isNotEmpty() })
                io.legado.app.domain.gateway.AppearanceAnchor(chapterIndex, chapterLabel, "S1") else null
            val classified = normalized.classified(words, guards[id]?.manualType(), witness)
            val completed = CardDesign.complete(classified).copy(chapterPresence = evidence)
            val old = previous?.document
            val document = if (old != null && old.voiceDesign.isNotBlank() && completed.voiceDesign.isBlank())
                completed.copy(voiceDesign = old.voiceDesign, voiceSource = old.voiceSource) else completed
            val changes = previous?.let { CardDesign.delta(it.document, document) }.orEmpty().toMutableList()
            val existingLinks = previous?.linkedCards.orEmpty().map { it.cardId }.toSet()
            fun peer(a: String, b: String) = when (id) { a -> b; b -> a; else -> null }
            links.values.mapNotNull { peer(it.lowInternalId, it.highInternalId) }.forEach { other ->
                if (historyByInternal[other]?.cardId !in existingLinks) changes += "关联：${(docs[other] ?: historyByInternal[other]?.document)?.base?.name?.value.orEmpty()}"
            }
            removedLinks.values.mapNotNull { peer(it.first, it.second) }.forEach { other ->
                if (historyByInternal[other]?.cardId in existingLinks) changes += "解除关联：${historyByInternal[other]?.displayName}"
            }
            val merged = redirects.filter { resolveMerged(it.toInternalId) == id }
            val op = when {
                planned.isNew -> "CREATE"
                merged.isNotEmpty() -> "MERGE"
                changes.isNotEmpty() && evidence.isNotEmpty() -> "UPDATE"
                evidence.any { it.kind == "出场" } -> "APPEAR"
                evidence.isNotEmpty() -> "MENTION"
                else -> ""
            }
            val reason = when (op) {
                "CREATE" -> "建卡：${document.base.name.value}"
                "MERGE" -> merged.joinToString("；") { "合入${historyByInternal[it.fromInternalId]?.displayName}：${it.reason}" }
                "UPDATE" -> CardDesign.joinChanges(changes)
                "APPEAR", "MENTION" -> ChapterEvidence.describe(ChapterEvidence.selected(evidence))
                else -> ""
            }
            planned.copy(document = document, changeOp = op, changeReason = reason,
                changeRefs = if (op == "APPEAR" || op == "MENTION") ChapterEvidence.selected(evidence).refs
                    else (evidence.flatMap { it.refs } + group.flatMap { it.changeRefs }).distinct())
        }

        DisguiseGuard.verify(finalized.associate { it.internalId to it.document }, historyByInternal, links.values, removedLinks.values, guards)
        return CardPublicationPlan(
            cards = finalized,
            links = links.values.toList(),
            removedLinkPairs = removedLinks.values.toList(),
            redirects = redirects,
            chapterInternalIds = chapterInternal.map(::resolveMerged).distinct(),
            tempMappings = tempMappings,
            warnings = warnings,
            userConstraints = userConstraints,
        )
    }

    private val inheritedVoiceStates = setOf(
        "魔化", "异化", "妖化", "兽化", "化形", "人形", "分身", "化身", "傀儡", "前世", "毁声",
    )

    private fun carriesBodyVoice(name: String): Boolean = Regex("[（(]([^）)]*)[）)]")
        .findAll(name).any { match -> inheritedVoiceStates.any { it in match.groupValues[1] } }

    private fun String.unicodeLength() = codePointCount(0, length)

    private fun mergeSummary(original: CardText, incoming: CardText): CardText {
        val oldText = original.text.trim()
        val newText = incoming.text.trim()
        val oldValid = oldText.isNotEmpty() && !CardExtractionContract.isAbsentChapterText(oldText)
        val newValid = newText.isNotEmpty() && !CardExtractionContract.isAbsentChapterText(newText)
        if (!newValid) return original
        if (!oldValid) return incoming.copy(refs = incoming.refs.distinct())
        val oldLength = oldText.unicodeLength()
        // 包含关系优先；否则仅用更长的文本替换不足 30 码点的短档案。
        val selected = when {
            oldText.contains(newText) -> original
            newText.contains(oldText) -> incoming
            oldLength < 30 && oldLength < newText.unicodeLength() -> incoming
            else -> original
        }
        return selected.copy(refs = (original.refs + incoming.refs).distinct())
    }

    // ---------------- 新卡 ----------------

    private fun newDocument(
        card: NewCard,
        labelOverride: String,
        voiceFromInternal: String?,
        resolve: (String?) -> String?,
    ): CardDocument {
        val displayName = RoleWords.clean(labelOverride.ifBlank { card.base.name.value })
        val aliasFacts = card.base.alias?.let { alias ->
            listOf(fact(alias)).filter { it.value != displayName }
        }.orEmpty()
        return CardDocument(
            base = CardBase(
                name = CardFact(displayName, card.base.name.reason, refs(card.base.name.ev)),
                roleType = fact(card.base.roleType),
                gender = fact(card.base.gender),
                age = fact(card.base.age),
                aliases = aliasFacts,
                bodyForm = card.base.bodyForm?.let(::fact) ?: CardFact("人形", "默认人形"),
            ),
            details = details(card.details),
            relations = card.relations.map { relation ->
                CardRelation(
                    targetId = resolve(relation.targetId),
                    targetName = relation.targetName,
                    relation = relation.relation,
                    reason = relation.reason,
                    refs = refs(relation.ev),
                )
            },
            events = if (card.event.text.isBlank()) emptyList() else listOf(CardEvent(chapterIndex, card.event.text, refs(card.event.ev))),
            doubts = card.doubts.map { fact(it) },
            summary = CardText(card.summary.text, refs(card.summary.ev)),
            voiceFrom = voiceFromInternal,
            voiceDesign = if (card.base.roleType.value == "核心" && voiceFromInternal == null) card.voiceDesign else "",
            portraitDesign = card.portraitDesign?.let { CardDesign.validPortrait(it, card.base.bodyForm?.value == "非人形") }.orEmpty(),
            portraitSource = card.portraitDesign?.let { CardDesign.validPortrait(it, card.base.bodyForm?.value == "非人形") }
                ?.takeIf(String::isNotBlank)?.let { CardDesign.MODEL }.orEmpty(),
        )
    }

    private fun fact(raw: ExtractionFact): CardFact =
        CardFact(raw.value, raw.reason, refs(raw.ev))

    private fun details(raw: ExtractionDetails): CardDetails = CardDetails(
        identity = raw.identity.map { fact(it) },
        faction = raw.faction.map { fact(it) },
        ability = raw.ability.map { fact(it) },
        appearance = raw.appearance.map { fact(it) },
        personality = raw.personality.map { fact(it) },
        speech = raw.speech.map { fact(it) },
        behavior = raw.behavior.map { fact(it) },
    )

    // ---------------- 修订 ----------------

    private fun applyRevision(
        document: CardDocument,
        revision: CardRevision,
        resolve: (String?) -> String?,
    ): CardDocument {
        var base = applyBaseUpdates(document.base, revision.baseUpdates)
        var details = document.details
        var relations = document.relations
        var doubts = document.doubts
        var events = document.events
        var summary = document.summary
        var voiceFrom = document.voiceFrom

        revision.detailUpdates.fields().forEach { (field, updates) ->
            details = withField(details, field, applyFactUpdates(details.fields()[field].orEmpty(), updates))
        }
        revision.relationAdds.forEach { add ->
            val target = resolve(add.targetId)
            relations = relations.filterNot { sameRelation(it, target, add.targetName, add.relation) } +
                CardRelation(
                    targetId = target,
                    targetName = add.targetName,
                    relation = add.relation,
                    reason = add.reason,
                    refs = refs(add.ev),
                )
        }
        revision.relationRemoves.forEach { remove ->
            val target = resolve(remove.targetId)
            relations = relations.filterNot { sameRelation(it, target, remove.targetName, remove.relation) }
        }
        doubts = applyFactUpdates(doubts, revision.doubtUpdates)
        revision.event?.let { event ->
            events = events.filterNot { it.chapterIndex == chapterIndex } +
                CardEvent(chapterIndex, event.text, refs(event.ev))
        }
        revision.summary?.let { summary = CardText(it.text, refs(it.ev)) }
        val voiceElement = revision.voiceFrom
        if (voiceElement != null) {
            voiceFrom = when {
                voiceElement is JsonNull -> null
                voiceElement is JsonPrimitive && voiceElement.isString -> resolve(voiceElement.content)
                else -> voiceFrom
            }
        }
        base = base.copy(name = base.name.copy(value = RoleWords.clean(base.name.value)))
        return document.copy(
            base = base,
            details = details,
            relations = relations,
            doubts = doubts,
            events = events.sortedBy { it.chapterIndex },
            summary = summary,
            voiceFrom = voiceFrom,
            portraitDesign = revision.portraitDesign?.takeIf { CardDesign.validPortrait(it, base.bodyForm.value == "非人形").isNotBlank() }
                ?: document.portraitDesign,
            portraitSource = if (revision.portraitDesign != null && CardDesign.validPortrait(revision.portraitDesign, base.bodyForm.value == "非人形").isNotBlank() && revision.detailUpdates.appearance.any { it.ev.isNotEmpty() })
                CardDesign.MODEL else document.portraitSource,
        )
    }

    private fun preserveUserLocks(
        original: CardDocument,
        updated: CardDocument,
        constraint: CardUserConstraint,
    ): CardDocument {
        fun lockedFact(field: String, current: CardFact): CardFact {
            val value = constraint.lockedValues[field] ?: return current
            return if (current.value == value) current else CardFact(value = value, reason = "用户锁定")
        }
        var base = updated.base.copy(
            name = lockedFact("name", updated.base.name),
            roleType = lockedFact("roleType", updated.base.roleType),
            gender = lockedFact("gender", updated.base.gender),
            age = lockedFact("age", updated.base.age),
            bodyForm = lockedFact("bodyForm", updated.base.bodyForm),
        )
        val mainKey = CardAliasProjection.normalize(base.name.value)
        var aliases = base.aliases.filterNot {
            CardAliasProjection.normalize(it.value) in constraint.deletedAliases ||
                CardAliasProjection.normalize(it.value) == mainKey
        }.toMutableList()
        if (base.roleType.value != "路人") {
            constraint.lockedAliases.forEach { raw ->
                val alias = raw.trim()
                val key = CardAliasProjection.normalize(alias)
                if (alias.isNotEmpty() && key !in constraint.deletedAliases && key != mainKey &&
                    aliases.none { CardAliasProjection.normalize(it.value) == key }
                ) aliases.add(CardFact(alias, "用户锁定"))
            }
        }
        if (base.roleType.value == "路人") aliases = mutableListOf()
        base = base.copy(aliases = aliases)
        return updated.copy(
            base = base,
            voiceDesign = constraint.lockedValues["voiceDesign"] ?: updated.voiceDesign,
            portraitDesign = constraint.lockedValues["portraitDesign"] ?: updated.portraitDesign,
            portraitSource = if ("portraitDesign" in constraint.lockedValues) CardDesign.USER else updated.portraitSource,
            voiceSource = if ("voiceDesign" in constraint.lockedValues) CardDesign.USER else updated.voiceSource,
            voiceFrom = if (constraint.voiceLocked) original.voiceFrom else updated.voiceFrom,
        )
    }

    private fun CardBase.valueFor(field: String): String = when (field) {
        "name" -> name.value
        "roleType" -> roleType.value
        "gender" -> gender.value
        "age" -> age.value
        "bodyForm" -> bodyForm.value
        else -> ""
    }

    private fun applyBaseUpdates(base: CardBase, updates: BaseUpdates?): CardBase {
        if (updates == null) return base
        var name = base.name
        var roleType = base.roleType
        var gender = base.gender
        var age = base.age
        var bodyForm = base.bodyForm
        val aliases = base.aliases.toMutableList()
        updates.name?.let { name = fact(it) }
        updates.roleType?.let { roleType = fact(it) }
        updates.gender?.let { gender = fact(it) }
        updates.age?.let { age = fact(it) }
        updates.bodyForm?.let { bodyForm = fact(it) }
        updates.addAliases.forEach { raw ->
            if (aliases.none { it.value == raw.value } && raw.value != name.value) aliases.add(fact(raw))
        }
        updates.removeAliases.forEach { raw -> aliases.removeAll { it.value == raw.value } }
        if (roleType.value == "路人") aliases.clear()
        return base.copy(name = name, roleType = roleType, gender = gender, age = age, aliases = aliases, bodyForm = bodyForm)
    }

    private fun factNormKey(raw: String): String = CardTextUtils.normalize(raw).ifEmpty { raw.trim() }

    private fun mergeRefs(old: List<CardRef>, incoming: List<CardRef>): List<CardRef> =
        (old + incoming).distinct()

    private fun mergeFactLists(existing: List<CardFact>, incoming: List<CardFact>): List<CardFact> {
        val merged = existing.toMutableList()
        incoming.forEach { fact ->
            val index = merged.indexOfFirst { factNormKey(it.value) == factNormKey(fact.value) }
            if (index < 0) merged.add(fact)
            else merged[index] = merged[index].copy(refs = mergeRefs(merged[index].refs, fact.refs))
        }
        return merged
    }

    private fun applyFactUpdates(existing: List<CardFact>, updates: List<FactUpdate>): List<CardFact> {
        val current = existing.toMutableList()
        updates.forEach { update ->
            val targetKey = factNormKey(update.target)
            val valueKey = factNormKey(update.value)
            when (update.action) {
                "add" -> {
                    val idx = current.indexOfFirst { factNormKey(it.value) == valueKey }
                    val incomingRefs = refs(update.ev)
                    if (idx < 0) current.add(CardFact(update.value, update.reason, incomingRefs))
                    else current[idx] = current[idx].copy(
                        reason = update.reason,
                        refs = mergeRefs(current[idx].refs, incomingRefs),
                    )
                }
                "update" -> {
                    val targetIdx = current.indexOfFirst { it.value == update.target }
                        .takeIf { it >= 0 }
                        ?: current.indexOfFirst { factNormKey(it.value) == targetKey }
                    val incomingRefs = refs(update.ev)
                    if (targetIdx >= 0) {
                        val old = current[targetIdx]
                        val mergedRefs = mergeRefs(old.refs, incomingRefs)
                        val duplicateIdx = current.indices.firstOrNull { it != targetIdx && factNormKey(current[it].value) == valueKey }
                        if (duplicateIdx == null) {
                            current[targetIdx] = CardFact(update.value, update.reason, mergedRefs)
                        } else {
                            val duplicate = current[duplicateIdx]
                            current[duplicateIdx] = CardFact(
                                update.value,
                                update.reason,
                                mergeRefs(duplicate.refs, mergedRefs),
                            )
                            current.removeAt(targetIdx)
                        }
                    } else {
                        val sameValue = current.indexOfFirst { factNormKey(it.value) == valueKey }
                        if (sameValue >= 0) current[sameValue] = current[sameValue].copy(
                            value = update.value,
                            reason = update.reason,
                            refs = mergeRefs(current[sameValue].refs, incomingRefs),
                        ) else current.add(CardFact(update.value, update.reason, incomingRefs))
                    }
                }
                "remove" -> current.removeAll { it.value == update.target || factNormKey(it.value) == targetKey }
            }
        }
        return current
    }

    private fun fact(value: String, reason: String, ev: List<Int>): CardFact =
        CardFact(value, reason, refs(ev))

    private fun sameRelation(relation: CardRelation, target: String?, targetName: String, word: String): Boolean {
        val sameTarget = when {
            target != null && relation.targetId != null -> target == relation.targetId
            else -> relation.targetName == targetName
        }
        return sameTarget && relation.relation == word
    }

    private fun withField(details: CardDetails, field: String, facts: List<CardFact>): CardDetails = when (field) {
        "identity" -> details.copy(identity = facts)
        "faction" -> details.copy(faction = facts)
        "ability" -> details.copy(ability = facts)
        "appearance" -> details.copy(appearance = facts)
        "personality" -> details.copy(personality = facts)
        "speech" -> details.copy(speech = facts)
        "behavior" -> details.copy(behavior = facts)
        else -> details
    }

    // ---------------- 重定向与收口 ----------------

    private fun redirectDocument(document: CardDocument, resolve: (String) -> String): CardDocument =
        document.copy(
            relations = document.relations.map { relation ->
                relation.targetId?.let { relation.copy(targetId = resolve(it)) } ?: relation
            },
            voiceFrom = document.voiceFrom?.let(resolve),
        )

    private fun normalizeDocument(document: CardDocument, resolve: (String) -> String): CardDocument {
        val base = document.base
        val displayName = base.name.value
        val visibleAliases = CardAliasProjection.visible(displayName, base.aliases.map { it.value }).toSet()
        val aliases = if (base.roleType.value == "路人") emptyList() else base.aliases
            .filter { it.value in visibleAliases }.distinctBy { CardAliasProjection.normalize(it.value) }
        val relations = document.relations.map { relation ->
            relation.targetId?.let { relation.copy(targetId = resolve(it)) } ?: relation
        }.distinctBy { Triple(it.targetId, it.targetName, it.relation) }
        val doubts = document.doubts.filter { it.value.isNotBlank() && it.value != "无" }
        return document.copy(
            base = base.copy(aliases = aliases),
            relations = relations,
            doubts = doubts,
            voiceFrom = document.voiceFrom?.let(resolve),
        )
    }
}
