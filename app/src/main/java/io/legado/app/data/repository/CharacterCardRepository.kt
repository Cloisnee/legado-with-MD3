package io.legado.app.data.repository

import io.legado.app.help.readaloud.cardfirst.withWitness
import androidx.room.withTransaction
import io.legado.app.help.readaloud.cardfirst.classified
import io.legado.app.domain.gateway.RoleWords
import io.legado.app.domain.gateway.GenericNameClassifier
import io.legado.app.data.AppDatabase
import io.legado.app.data.dao.readaloud.CharacterCardDao
import io.legado.app.data.dao.readaloud.ChapterCardDao
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardVoiceEntity
import io.legado.app.data.entities.readaloud.RaCardLinkEntity
import io.legado.app.data.entities.readaloud.RaCardChangeEntity
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardAliasProjection
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.domain.model.readaloud.archive.ArchiveRoster
import io.legado.app.domain.model.readaloud.archive.ArchiveScope
import io.legado.app.help.readaloud.cardfirst.CardDesign
import io.legado.app.help.readaloud.cardfirst.CardHistoryView
import io.legado.app.help.readaloud.cardfirst.CardTextUtils
import io.legado.app.help.readaloud.cardfirst.PromptLinkedCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.UUID
import kotlinx.collections.immutable.toImmutableList

@androidx.compose.runtime.Stable
data class CardArchiveRow(
    val internalId: String,
    val officialId: String,
    val displayName: String,
    val aliases: kotlinx.collections.immutable.ImmutableList<String>,
    val roleType: String,
    val gender: String,
    val ageBand: String,
    val summary: String,
    val voiceLabel: String,
    val portraitPath: String,
)

/**
 * 人物卡读取与人工维护：ASOF 版本、当前主名、双向关联、重定向、一卡一声线。
 * 列表投影只做展示用途的过滤在 UI 层；仓库永远返回全量卡，避免历史窗/关系丢人。
 */
class CharacterCardRepository(
    internal val database: AppDatabase,
    private val cardDao: CharacterCardDao,
    private val chapterCardDao: ChapterCardDao,
    private val overrides: RaPlanARepository = RaPlanARepository(database, database.raPlanADao),
    private val classifier: GenericNameClassifier = RoleWords.empty,
) {

    // ---------------- 基础读取 ----------------

    suspend fun cards(bookKey: String): List<RaCardEntity> = withContext(Dispatchers.IO) {
        cardDao.cards(bookKey)
    }

    internal suspend fun redirectIndex(book: String): Map<String,String> {
        val edges = cardDao.redirectsOfBook(book).associate { it.fromCardId to it.toCardId }
        val result = hashMapOf<String,String>()
        for (id in edges.keys) {
            var root = id
            val seen = linkedSetOf<String>()
            while (root in edges && root !in result) {
                check(seen.add(root)) { "人物卡合并环" }
                root = edges.getValue(root)
            }
            val target = result[root] ?: root
            for (node in seen) result[node] = target
        }
        return result
    }

    internal suspend fun actorIndex(book: String, ids: Set<String>? = null) = if (ids == null) cardDao.actorIndex(book)
        else ids.chunked(800).flatMap { cardDao.actorChanges(book, it) }

    /**
     * 档案/立绘共用的名册：一次轻列投影＋一次章节名册查询，按当章有效重定向归并。
     * 只读本源当前 build 认可的章节；纯提及、零台词和仅建卡的章也在。
     */
    suspend fun archiveRoster(bookKey: String, sourceKey: String): ArchiveRoster = database.withTransaction {
        val rows = cardDao.actorIndex(bookKey)
        val byId = rows.associateBy { it.internalId }
        val links = redirectIndex(bookKey)
        fun resolve(id: String): String = (links[id] ?: id).also { check(it in byId) { "名册中有未解析的人物" } }
        val chapters = sortedMapOf<Int, List<String>>()
        if (sourceKey.isNotBlank()) chapterCardDao.active(bookKey, sourceKey).forEach { row ->
            chapters[row.chapterIndex] = RaJsonCodec.decode<List<String>>(row.cardIdsJson)
                .mapNotNull(::resolve).distinct()
        }
        ArchiveRoster(
            scope = ArchiveScope(bookKey, sourceKey),
            people = rows.map { it.internalId },
            typeOf = rows.associate { it.internalId to it.roleType },
            chapterIds = chapters,
        )
    }

    suspend fun archiveRows(bookKey: String): List<CardArchiveRow> = withContext(Dispatchers.IO) {
        actorIndex(bookKey).map { card ->
            CardArchiveRow(
                internalId = card.internalId,
                officialId = card.cardId,
                displayName = card.displayName,
                aliases = CardAliasProjection.visible(card.displayName, RaJsonCodec.decode<List<String>>(card.aliasesJson)).toImmutableList(),
                roleType = card.roleType,
                gender = card.gender,
                ageBand = card.ageBand,
                summary = card.summaryText,
                voiceLabel = if (card.voiceMode == null || card.voiceMode == "pool") card.voiceTag.orEmpty() else "专属声线",
                portraitPath = card.portraitPath,
            )
        }
    }

    suspend fun allCards(bookKey: String): List<RaCardEntity> = withContext(Dispatchers.IO) {
        cardDao.allCards(bookKey)
    }

    suspend fun card(internalId: String): RaCardEntity? = withContext(Dispatchers.IO) {
        cardDao.cardByInternalId(internalId)
    }

    data class MergedSource(
        val fromInternalId: String, val displayName: String, val officialId: String,
        val createdChapter: Int, val reason: String,
    )

    suspend fun mergedSources(bookKey: String, id: String) = database.withTransaction {
        cardDao.redirectsTo(bookKey, id).mapNotNull { edge ->
            cardDao.cardByInternalId(edge.fromCardId)?.takeIf { it.bookKey == bookKey }?.let { source ->
                MergedSource(source.internalId, source.displayName, source.cardId, edge.createdChapter, edge.reason)
            }
        }
    }

    suspend fun changesOfCard(bookKey: String, internalId: String) = withContext(Dispatchers.IO) {
        val changes = cardDao.changesOfCard(bookKey, internalId).toMutableList()
        val scripts = database.raBuildDao.allBuildsOf(bookKey).mapNotNullTo(hashSetOf()) { it.analysisId }
        val versions = cardDao.versionsOfCard(bookKey, internalId).associateBy { it.cardBuildId }
        for (script in database.raBuildDao.allAnalysesOf(bookKey).filter { it.id in scripts }) {
            val spoken = SpokenPresence.overlay(script)[internalId] ?: continue
            val version = versions[script.cardBuildId] ?: continue
            val old = changes.singleOrNull { it.source == "ai" && it.requestKey == script.cardBuildId }
            val change = SpokenPresence.change(version, spoken, old) ?: continue
            if (old != null) changes.remove(old)
            changes.add(change)
        }
        changes.sortedByDescending { it.createdAt }
    }

    suspend fun recordChange(
        bookKey: String,
        internalId: String,
        chapterIndex: Int,
        op: String,
        reason: String,
        beforeJson: String = "{}",
        afterJson: String = "{}",
    ) = withContext(Dispatchers.IO) {
        cardDao.insertChange(
            RaCardChangeEntity(
                id = UUID.randomUUID().toString(),
                bookKey = bookKey,
                internalCardId = internalId,
                chapterIndex = chapterIndex,
                op = op,
                beforeJson = beforeJson,
                afterJson = afterJson,
                reason = reason,
                source = "user",
                createdAt = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun cardByOfficialId(bookKey: String, cardId: String): RaCardEntity? = withContext(Dispatchers.IO) {
        cardDao.cardByOfficialId(bookKey, cardId)
    }

    /** 原始归属保留在版本中；关系读取跟随存活卡，撤销合并即可恢复原始边。 */
    suspend fun document(card: RaCardEntity): CardDocument? = withContext(Dispatchers.IO) {
        val documents = cardDao.allCards(card.bookKey).mapNotNull { row ->
            decode(row.cardDocumentJson)?.let { row.internalId to it }
        }.toMap()
        val redirects = cardDao.redirectsOfBook(card.bookKey).associate { it.fromCardId to it.toCardId }
        projectDocument(card.internalId, documents, redirects)
    }

    private fun resolveRedirect(id: String, redirects: Map<String, String>): String {
        var current = id
        val seen = HashSet<String>()
        while (seen.add(current)) current = redirects[current] ?: return current
        error("人物卡合并环")
    }

    private fun projectDocument(
        internalId: String,
        documents: Map<String, CardDocument>,
        redirects: Map<String, String>,
        families: Map<String, List<CardDocument>>? = null,
    ): CardDocument? {
        val survivor = resolveRedirect(internalId, redirects)
        val document = documents[survivor] ?: return null
        val relations = (families?.get(survivor) ?: documents.filterKeys { resolveRedirect(it, redirects) == survivor }.values)
            .flatMap { it.relations }.map { relation ->
                val target = relation.targetId?.let { resolveRedirect(it, redirects) }
                relation.copy(targetId = target, targetName = documents[target]?.base?.name?.value ?: relation.targetName)
            }.filterNot { it.targetId == survivor }
            .distinctBy { (it.targetId ?: it.targetName) to it.relation }
        return document.copy(relations = relations, voiceFrom = document.voiceFrom?.let { resolveRedirect(it, redirects) })
    }

    private fun projectLinks(
        links: List<RaCardLinkEntity>,
        redirects: Map<String, String>,
    ): List<RaCardLinkEntity> = links.mapNotNull { link ->
        val left = resolveRedirect(link.lowCardId, redirects)
        val right = resolveRedirect(link.highCardId, redirects)
        if (left == right) null else link.copy(lowCardId = minOf(left, right), highCardId = maxOf(left, right))
    }.distinctBy { it.lowCardId to it.highCardId }

    /** 单调水位存在既有身份事件表；删章/删卡不回收，整书删除才清除。 */
    suspend fun nextCardNumber(bookKey: String): Int = withContext(Dispatchers.IO) {
        val used = database.raPlanADao.event(bookKey, numberWatermarkId(bookKey))?.afterJson?.toIntOrNull() ?: 0
        maxOf(used, cardDao.maxCardNumber(bookKey) ?: 0) + 1
    }

    suspend fun rememberCardNumber(bookKey: String, number: Int) {
        val previous = database.raPlanADao.event(bookKey, numberWatermarkId(bookKey))
        if (number <= (previous?.afterJson?.toIntOrNull() ?: 0)) return
        database.raPlanADao.upsertEvent(io.legado.app.data.entities.readaloud.RaIdentityEventEntity(
            id = numberWatermarkId(bookKey), bookKey = bookKey, op = "CARD_NUMBER",
            afterJson = number.toString(), source = "SYSTEM", reason = "已发布正式编号水位，禁止回收",
        ))
    }

    private fun numberWatermarkId(bookKey: String): String =
        UUID.nameUUIDFromBytes("$bookKey|card-number-watermark".toByteArray(Charsets.UTF_8)).toString()

    fun decode(json: String): CardDocument? =
        runCatching { RaJsonCodec.decode<CardDocument>(json) }.getOrNull()

    fun encode(document: CardDocument): String = RaJsonCodec.encode(document)

    fun encodeRefs(refs: List<io.legado.app.domain.model.readaloud.cards.CardRef>): String =
        if (refs.isEmpty()) "[]" else RaJsonCodec.encode(refs)

    /** 内部 UUID → 存活内部 UUID（跟随 redirect，检测环）。 */
    suspend fun resolveInternal(bookKey: String, internalId: String): String? = withContext(Dispatchers.IO) {
        var cursor = internalId
        val seen = LinkedHashSet<String>()
        while (true) {
            if (!seen.add(cursor)) return@withContext null
            val redirect = cardDao.redirect(cursor) ?: break
            if (redirect.bookKey != bookKey) break
            cursor = redirect.toCardId
        }
        cursor.takeIf { cardDao.cardByInternalId(it) != null }
    }

    // ---------------- 历史窗语料 ----------------

    /**
     * 取本章以前所有有效卡：文档按 asOf(N-1) 快照，不读未来 head；
     * lastAppearanceChapter 只统计 `< N` 的当前批次有效出场证据。
     */
    suspend fun historyCorpus(bookKey: String, chapterIndex: Int, sourceKey: String? = null): List<CardHistoryView> =
        withContext(Dispatchers.IO) {
            val allCards = cardDao.allCards(bookKey)
            if (allCards.isEmpty()) return@withContext emptyList()
            val internalToOfficial = allCards.associate { it.internalId to it.cardId }
            val roots = database.raBuildDao.allBuildsOf(bookKey).filter {
                it.chapterIndex < chapterIndex && (sourceKey == null || sourceKey == it.sourceKey) &&
                    it.state in setOf("SCRIPT_READY", "CARDS_READY")
            }
            val active = roots.mapTo(hashSetOf()) { it.cardBuildId }
            val owners = chapterCardDao.originals(bookKey).associateBy { it.cardBuildId }
            // The head graph may already contain a reveal in a different source or a future chapter.
            val persistedRedirects = cardDao.redirectsOfBook(bookKey).filter { it.createdChapter < chapterIndex }
            val persistedLinks = cardDao.linksOfBook(bookKey).filter { it.sourceChapter < chapterIndex }
            val redirects = persistedRedirects.filter { sourceKey == null || it.source != "ai" }
                .associateTo(linkedMapOf()) { it.fromCardId to it.toCardId }
            val visibleLinks = linkedMapOf<Pair<String, String>, RaCardLinkEntity>()
            if (sourceKey != null) {
                val liveRedirects = persistedRedirects.associateBy { it.fromCardId }
                for (root in roots.sortedBy { it.chapterIndex }) {
                    val graph = RaJsonCodec.decode<Map<String, List<List<String>>>>(owners.getValue(root.cardBuildId).graphJson)
                    for ((a, b) in graph["removed"].orEmpty()) visibleLinks.remove(a to b)
                    for ((a, b) in graph["links"].orEmpty()) visibleLinks[a to b] =
                        RaCardLinkEntity(root.cardBuildId, bookKey, a, b, sourceChapter = root.chapterIndex)
                    for ((from, to) in graph["redirects"].orEmpty()) {
                        // An explicitly undone merge must not return from a historical batch.
                        if (liveRedirects[from]?.source == "ai") redirects[from] = to
                    }
                }
            }
            persistedLinks.filter { sourceKey == null || it.source != "ai" }.forEach { visibleLinks[it.lowCardId to it.highCardId] = it }
            val cards = allCards.filter { it.internalId !in redirects }
            val scriptIds = roots.mapNotNullTo(hashSetOf()) { it.analysisId }
            val seen = hashMapOf<String, MutableSet<Int>>()
            val allVersions = cardDao.versionsOfBook(bookKey)
            val published = allVersions.asSequence().filterNot { it.inputRevisionHash.startsWith("manual-split:") }
                .mapTo(hashSetOf()) { it.internalCardId }
            val snapshots = chapterCardDao.inSource(bookKey, sourceKey, allVersions.filter {
                it.isCurrent && it.cardBuildId in active && it.chapterIndex < chapterIndex
            }).sortedBy { it.chapterIndex }
            val replay = hashMapOf<String, CardDocument>()
            snapshots.forEach { version ->
                val owner = owners.getValue(version.cardBuildId)
                val doc = requireNotNull(decode(version.cardDocumentJson))
                val last = replay[version.internalCardId]
                val parent = version.priorDocumentJson.takeIf(String::isNotBlank)?.let { requireNotNull(decode(it)) }
                replay[version.internalCardId] = if (last != null && parent != null && last != parent)
                    PublicationDelta.replay(last, parent, doc) else doc
                val valid = doc.chapterPresence.any { evidence -> evidence.refs.any { ref ->
                    ref.bookKey == bookKey && ref.ownerId == owner.cardBuildId && ref.ownerKind == "cards" &&
                        ref.chapterIndex == owner.chapterIndex && ref.sourceKey == owner.sourceKey && ref.contentHash == owner.contentHash &&
                        ref.sliceNo in 1..owner.expectedN
                } }
                if (valid) seen.getOrPut(resolveRedirect(version.internalCardId, redirects)) { hashSetOf() }.add(version.chapterIndex)
            }
            val spoken = mutableMapOf<String, Pair<Int, String>>()
            database.raBuildDao.allAnalysesOf(bookKey).filter { it.id in scriptIds }.sortedBy { it.chapterIndex }.forEach { analysis ->
                for (id in SpokenPresence.overlay(analysis).keys) {
                    seen.getOrPut(resolveRedirect(id, redirects)) { hashSetOf() }.add(analysis.chapterIndex)
                    spoken.putIfAbsent(id, analysis.chapterIndex to owners.getValue(analysis.cardBuildId).label)
                }
            }
            val overridesByCard = database.raPlanADao.overridesOfBook(bookKey).groupBy { it.subjectKey }
            val versionsByCard = snapshots.groupBy { it.internalCardId }.mapValues { (_, versions) -> versions.maxBy { it.chapterIndex } }
            val documents = HashMap<String, CardDocument>()
            allCards.forEach { card ->
                val version = versionsByCard[card.internalId]
                val baseDoc = replay[card.internalId]
                    ?: card.takeIf { it.userEdited && it.currentChapter < chapterIndex &&
                        (sourceKey == null || it.internalId !in published) }?.cardDocumentJson?.let(::decode)
                if (baseDoc != null) {
                    val index = card.firstAppearanceIndex
                    val anchored = if (sourceKey != null) {
                        spoken[card.internalId]?.let { (ch, label) -> baseDoc.withWitness(ch, label, "S3") } ?: baseDoc
                    } else if (index != null && index < chapterIndex && card.firstAppearanceLabel.isNotBlank())
                        baseDoc.withWitness(index, card.firstAppearanceLabel, "已发布") else baseDoc
                    documents[card.internalId] = applyUserOverrides(
                        anchored,
                        snapshotCreatedAt = version?.createdAt ?: 0L,
                        overrides = overridesByCard[card.internalId].orEmpty(),
                    )
                }
            }
            val links = projectLinks(visibleLinks.values.toList(), redirects)
            val linksByCard = HashMap<String, MutableList<Pair<String, String>>>()
            links.forEach { link ->
                linksByCard.getOrPut(link.lowCardId) { ArrayList() }.add(link.highCardId to link.reason)
                linksByCard.getOrPut(link.highCardId) { ArrayList() }.add(link.lowCardId to link.reason)
            }
            val families = documents.entries.groupBy({ resolveRedirect(it.key, redirects) }, { it.value })
            cards.mapNotNull { card ->
                val document = projectDocument(card.internalId, documents, redirects, families) ?: return@mapNotNull null
                if (card.firstChapter >= chapterIndex) return@mapNotNull null
                val appearance = seen[card.internalId].orEmpty()
                val displayName = document.base.name.value
                val linked = linksByCard[card.internalId].orEmpty().mapNotNull { (other, _) ->
                    val otherCardId = internalToOfficial[other] ?: return@mapNotNull null
                    val otherDocument = documents[other] ?: return@mapNotNull null
                    PromptLinkedCard(otherCardId, otherDocument.base.name.value, otherDocument.summary.text)
                }
                CardHistoryView(
                    internalId = card.internalId,
                    cardId = card.cardId,
                    displayName = displayName,
                    roleType = document.base.roleType.value,
                    gender = document.base.gender.value,
                    ageBand = document.base.age.value,
                    aliases = CardAliasProjection.visible(document.base.name.value, document.base.aliases.map { it.value }).toImmutableList(),
                    document = document,
                    linkedCards = linked,
                    firstChapter = card.firstChapter,
                    lastAppearanceChapter = appearance.maxOrNull() ?: -1,
                    appearanceCount = appearance.size,
                    hasOpenDoubts = document.doubts.isNotEmpty(),
                    detailCount = document.details.effectiveCount,
                    detailsByField = document.details.fields().mapValues { (_, facts) ->
                        facts.flatMap { CardTextUtils.cjkBigrams(CardTextUtils.normalize(it.value)) }.toSet()
                    },
                    relationIdKeys = document.relations.mapNotNull { relation ->
                        relation.targetId?.let { target ->
                            internalToOfficial[target]?.let { official ->
                                "$official|${CardTextUtils.normalize(relation.relation)}"
                            }
                        }
                    }.toSet(),
                    relationNameKeys = document.relations.map {
                        "${CardTextUtils.baseName(it.targetName)}|${CardTextUtils.normalize(it.relation)}"
                    }.toSet(),
                    factions = document.details.faction.map { CardTextUtils.normalize(it.value) }
                        .filter { it.isNotEmpty() }.toSet(),
                    profileText = buildString {
                        append(document.summary.text)
                        document.events.forEach { append(' ').append(it.text) }
                    },
                    cardRevision = card.cardRevision,
                )
            }
        }

    internal fun applyUserOverrides(
        baseDoc: CardDocument,
        snapshotCreatedAt: Long,
        overrides: List<io.legado.app.data.entities.readaloud.RaUserOverrideEntity>,
    ): CardDocument {
        var base = baseDoc.base
        val deletions = overrides.filter { it.fieldKey.startsWith("alias:") && it.deleted && it.locked }
        val deletedKeys = deletions.flatMap { override ->
            listOf(override.fieldKey.removePrefix("alias:"), CardAliasProjection.normalize(override.value))
        }.filter(String::isNotEmpty).toSet()
        overrides.forEach { override ->
            if (override.fieldKey in setOf("name", "roleType", "gender", "age", "bodyForm") &&
                !override.deleted && override.value.isNotBlank() &&
                (override.locked || override.updatedAt > snapshotCreatedAt)
            ) {
                val old = when (override.fieldKey) {
                    "name" -> base.name
                    "roleType" -> base.roleType
                    "gender" -> base.gender
                    "bodyForm" -> base.bodyForm
                    else -> base.age
                }
                val fact = old.copy(value = override.value.trim(), reason = "用户手动修改")
                base = when (override.fieldKey) {
                    "name" -> base.copy(name = fact)
                    "roleType" -> base.copy(roleType = fact)
                    "gender" -> base.copy(gender = fact)
                    "bodyForm" -> base.copy(bodyForm = fact)
                    else -> base.copy(age = fact)
                }
            }
        }
        var aliases = base.aliases.filterNot { alias ->
            CardAliasProjection.normalize(alias.value) in deletedKeys
        }
        if (base.roleType.value != "路人") {
            overrides.asSequence()
                .filter { it.fieldKey.startsWith("alias:") && !it.deleted && it.locked }
                .forEach { override ->
                    val value = override.value.trim()
                    val normalized = CardAliasProjection.normalize(value)
                    val main = CardAliasProjection.normalize(base.name.value)
                    if (value.isNotEmpty() && normalized !in deletedKeys && normalized != main &&
                        aliases.none { CardAliasProjection.normalize(it.value) == normalized }
                    ) {
                        aliases = aliases + CardFact(value, "用户手动添加")
                    }
                }
        }
        base = base.copy(
            aliases = if (base.roleType.value == "路人") emptyList() else aliases.filterNot {
                CardAliasProjection.normalize(it.value) == CardAliasProjection.normalize(base.name.value)
            },
        )
        fun design(field: String) = overrides.firstOrNull {
            it.fieldKey == field && !it.deleted && (it.locked || it.updatedAt > snapshotCreatedAt)
        }?.value
        val portrait = design("portraitDesign")
        val voice = design("voiceDesign")
        return baseDoc.copy(base = base, voiceDesign = voice ?: baseDoc.voiceDesign,
            portraitDesign = portrait ?: baseDoc.portraitDesign,
            portraitSource = if (portrait != null) "手动" else baseDoc.portraitSource,
            voiceSource = if (voice != null) "手动" else baseDoc.voiceSource)
    }

    suspend fun linksOfBook(bookKey: String) = withContext(Dispatchers.IO) {
        val redirects = cardDao.redirectsOfBook(bookKey).associate { it.fromCardId to it.toCardId }
        projectLinks(cardDao.linksOfBook(bookKey), redirects)
    }

    suspend fun linksOfCard(bookKey: String, internalId: String) = withContext(Dispatchers.IO) {
        val resolved = resolveInternal(bookKey, internalId) ?: return@withContext emptyList()
        linksOfBook(bookKey).filter { it.lowCardId == resolved || it.highCardId == resolved }
    }

    suspend fun addLink(bookKey: String, leftId: String, rightId: String, reason: String) =
        withContext(Dispatchers.IO) {
            if (leftId == rightId) return@withContext
            val left = cardDao.cardByInternalId(leftId) ?: return@withContext
            val right = cardDao.cardByInternalId(rightId) ?: return@withContext
            if (left.bookKey != bookKey || right.bookKey != bookKey) return@withContext
            val low = minOf(leftId, rightId)
            val high = maxOf(leftId, rightId)
            val now = System.currentTimeMillis()
            cardDao.upsertLink(
                RaCardLinkEntity(
                    id = "link_${RaPlanARepository.digest("$bookKey|$low|$high")}",
                    bookKey = bookKey,
                    lowCardId = low,
                    highCardId = high,
                    reason = reason,
                    source = "user",
                    sourceChapter = maxOf(left.lastChapter, right.lastChapter),
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }

    suspend fun currentVersionsAt(bookKey: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        cardDao.currentVersionsAt(bookKey, chapterIndex)
    }

    suspend fun versionsForBuild(bookKey: String, cardBuildId: String) = withContext(Dispatchers.IO) {
        cardDao.versionsForBuild(bookKey, cardBuildId)
    }

    suspend fun versionAt(bookKey: String, internalId: String, chapterIndex: Int) = withContext(Dispatchers.IO) {
        val v = cardDao.versionAt(bookKey, internalId, chapterIndex) ?: return@withContext null
        val script = database.raBuildDao.allBuildsOf(bookKey).filter { it.cardBuildId == v.cardBuildId }
            .mapNotNull { it.analysisId }.distinct().singleOrNull()?.let { database.raBuildDao.getAnalysisById(it) }
        SpokenPresence.project(v, script?.let { SpokenPresence.overlay(it)[internalId] })
    }

    // ---------------- 声线（严格一卡一行） ----------------

    suspend fun voice(internalId: String): RaCardVoiceEntity? = withContext(Dispatchers.IO) {
        cardDao.voice(internalId)
    }

    suspend fun voicesOfBook(bookKey: String): List<RaCardVoiceEntity> = withContext(Dispatchers.IO) {
        cardDao.voicesOfBook(bookKey)
    }

    suspend fun bindVoice(entity: RaCardVoiceEntity) = withContext(Dispatchers.IO) {
        cardDao.upsertVoice(entity)
    }

    // ---------------- 人工维护 ----------------

    suspend fun updateDisplayName(bookKey: String, internalId: String, newName: String, locked: Boolean = true) {
        val rules = classifier.snapshot()
        val name = RoleWords.clean(newName)
        require(name.isNotBlank() && !io.legado.app.utils.ChapterLabels.hasPasserbySuffix(name)) { "无效主名" }
        database.withTransaction {
            val card = requireNotNull(cardDao.cardByInternalId(internalId)?.takeIf { it.bookKey == bookKey && it.status == "ACTIVE" })
            val doc = requireNotNull(decode(card.cardDocumentJson))
            val fields = overrides.overrides(bookKey,internalId)
            val manual = fields.singleOrNull { it.fieldKey == "roleType" && !it.deleted }?.value
            val updated = doc.copy(base = doc.base.copy(name = doc.base.name.copy(value = name,reason = "用户手动修改")))
                .classified(rules,manual,null)
            val removed = doc.base.aliases - updated.base.aliases.toSet()
            check(fields.none { f -> f.fieldKey.startsWith("alias:") && f.locked && !f.deleted &&
                removed.any { RoleWords.key(it.value) == RoleWords.key(f.value) } }) { "与锁定别名冲突，请先解除" }
            overrides.applyUserOverride(bookKey,internalId,"name",name,false,locked,"用户手动修改主名") {
                saveProjection(card,updated)
                recordChange(bookKey,internalId,card.lastChapter,"FIELD","修改主名：${card.displayName} → ${updated.base.name.value}")
            }
        }
    }

    internal suspend fun saveProjection(card: RaCardEntity, doc: CardDocument) {
        cardDao.saveExistingCard(card.copy(displayName = doc.base.name.value, roleType = doc.base.roleType.value,
            gender = doc.base.gender.value, ageBand = doc.base.age.value,
            typeOrigin = doc.classification, cardDocumentJson = encode(doc), aliasesJson = encodeAliases(doc),
            summaryText = doc.summary.text, firstAppearanceIndex = doc.firstAppearanceIndex,
            firstAppearanceLabel = doc.firstAppearanceLabel,
            cardRevision = card.cardRevision + 1,userEdited = true,updatedAt = System.currentTimeMillis()))
    }

    suspend fun updateBase(
        bookKey: String,
        internalId: String,
        name: String? = null,
        roleType: String? = null,
        gender: String? = null,
        ageBand: String? = null,
        bodyForm: String? = null,
        voiceDesign: String? = null,
        portraitDesign: String? = null,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val card = cardDao.cardByInternalId(internalId) ?: return@withTransaction
            val document = decode(card.cardDocumentJson) ?: return@withTransaction
            fun fact(value: String, old: CardFact) =
                if (value == old.value) old else old.copy(value = value, reason = "用户手动修改")
            val base = document.base
            require(card.bookKey == bookKey)
            require(gender == null || gender == "男" || gender == "女") { "性别仅支持男、女" }
            val updated = CardDesign.complete(document.copy(voiceDesign = voiceDesign ?: document.voiceDesign,
                voiceSource = if (voiceDesign == null) document.voiceSource else "手动",
                portraitSource = if (portraitDesign == null) document.portraitSource else "手动",
                portraitDesign = portraitDesign ?: document.portraitDesign, base = base.copy(
                name = name?.let { fact(it.trim(), base.name) } ?: base.name,
                roleType = roleType?.let { fact(it, base.roleType) } ?: base.roleType,
                gender = gender?.let { fact(it, base.gender) } ?: base.gender,
                age = ageBand?.let { fact(it, base.age) } ?: base.age,
                bodyForm = bodyForm?.let { base.bodyForm.copy(value = it, reason = "用户手动修改") } ?: base.bodyForm,
            )))
            val displayName = updated.base.name.value
            cardDao.updateHead(
                internalId = internalId,
                displayName = displayName,
                roleType = updated.base.roleType.value,
                gender = updated.base.gender.value,
                ageBand = updated.base.age.value,
                aliasesJson = encodeAliases(updated),
                hasOpenDoubts = updated.doubts.isNotEmpty(),
                documentJson = encode(updated),
                lastChapter = card.lastChapter,
                currentChapter = card.currentChapter,
                appearanceCount = card.appearanceCount,
                updatedAt = System.currentTimeMillis(),
            )
            cardDao.markUserEdited(internalId, System.currentTimeMillis())
        }
    }

    suspend fun addAlias(bookKey: String, internalId: String, alias: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val card = cardDao.cardByInternalId(internalId) ?: return@withTransaction
            val document = decode(card.cardDocumentJson) ?: return@withTransaction
            val clean = alias.trim()
            if (clean.isEmpty() || CardAliasProjection.normalize(clean) == CardAliasProjection.normalize(document.base.name.value)) return@withTransaction
            if (document.base.aliases.any { CardAliasProjection.normalize(it.value) == CardAliasProjection.normalize(clean) }) return@withTransaction
            val updated = document.copy(base = document.base.copy(
                aliases = document.base.aliases + CardFact(clean, "用户手动添加"),
            ))
            cardDao.updateHead(
                internalId, card.displayName, card.roleType, card.gender, card.ageBand,
                encodeAliases(updated), updated.doubts.isNotEmpty(), encode(updated),
                card.lastChapter, card.currentChapter, card.appearanceCount,
                System.currentTimeMillis(),
            )
            cardDao.markUserEdited(internalId, System.currentTimeMillis())
        }
    }

    suspend fun removeAlias(bookKey: String, internalId: String, alias: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val card = cardDao.cardByInternalId(internalId) ?: return@withTransaction
            val document = decode(card.cardDocumentJson) ?: return@withTransaction
            val updated = document.copy(base = document.base.copy(
                aliases = document.base.aliases.filterNot { it.value == alias },
            ))
            cardDao.updateHead(
                internalId, card.displayName, card.roleType, card.gender, card.ageBand,
                encodeAliases(updated), updated.doubts.isNotEmpty(), encode(updated),
                card.lastChapter, card.currentChapter, card.appearanceCount,
                System.currentTimeMillis(),
            )
            cardDao.markUserEdited(internalId, System.currentTimeMillis())
        }
    }

    suspend fun updatePortrait(internalId: String, path: String) = withContext(Dispatchers.IO) {
        cardDao.updatePortrait(internalId, path, System.currentTimeMillis())
    }

    suspend fun setVoiceLock(internalId: String, locked: Boolean) = withContext(Dispatchers.IO) {
        val voice = cardDao.voice(internalId) ?: return@withContext
        cardDao.upsertVoice(
            voice.copy(
                locked = locked,
                voiceRevision = voice.voiceRevision + 1,
                source = "user",
                updatedAt = System.currentTimeMillis(),
            ),
        )
    }

    /** 以库中最新的别名为准；编辑、墓碑、用户锁和变更记录原子提交，保留未改项的证据。 */
    suspend fun editAlias(bookKey: String, id: String, old: String?, replacement: String?) {
        val rules = if (replacement == null) null else classifier.snapshot()
        database.withTransaction {
            val card = cardDao.cardByInternalId(id)?.takeIf { it.bookKey == bookKey && it.status != "MERGED" }
                ?: error("原人物卡不存在")
            val document = decode(card.cardDocumentJson) ?: error("原人物档案损坏")
            val oldKey = old?.let(CardAliasProjection::normalize)
            val name = replacement?.trim()
            val newKey = name?.let(CardAliasProjection::normalize)
            val aliases = document.base.aliases
            if (oldKey != null) require(aliases.any { CardAliasProjection.normalize(it.value) == oldKey }) { "该别名已不存在" }
            if (newKey != null) {
                require(card.roleType != "路人" && !requireNotNull(rules).banned(requireNotNull(name))) { "路人或禁用词不能添加别名" }
                require(newKey.isNotEmpty()) { "别名不能为空" }
                require(newKey != CardAliasProjection.normalize(card.displayName)) { "别名不能与主名相同" }
                require(oldKey == newKey || aliases.none { CardAliasProjection.normalize(it.value) == newKey }) { "别名已存在" }
            } else require(old != null)
            val edited = aliases.filterNot { CardAliasProjection.normalize(it.value) == oldKey } +
                listOfNotNull(name?.let { CardFact(it, "用户手动修改") })
            val updated = document.copy(base = document.base.copy(aliases = edited))
            val now = System.currentTimeMillis()
            cardDao.updateHead(id, card.displayName, card.roleType, card.gender, card.ageBand,
                encodeAliases(updated), updated.doubts.isNotEmpty(), encode(updated),
                card.lastChapter, card.currentChapter, card.appearanceCount, now)
            cardDao.markUserEdited(id, now)
            if (old != null && oldKey != newKey) overrides.applyUserOverride(bookKey, id, "alias:$oldKey", old, true, true)
            if (name != null) overrides.applyUserOverride(bookKey, id, "alias:$newKey", name, false, true)
            val (op, reason) = when {
                old == null -> "ALIAS_ADD" to "手动添加别名：$name"
                name == null -> "ALIAS_REMOVE" to "手动删除别名：$old"
                else -> "ALIAS_RENAME" to "别名「$old」修改为「$name」"
            }
            fun snapshot(doc: CardDocument) = RaJsonCodec.encode(mapOf("aliases" to doc.base.aliases.map { it.value }))
            recordChange(bookKey, id, card.lastChapter, op, reason, snapshot(document), snapshot(updated))
        }
    }

    /**
     * 将现有别名释放成独立人物卡。原卡别名移除、抑制覆盖、新卡编号/插入与双侧审计记录
     * 在同一个 Room 事务里提交，避免中途失败留下“别名已删但新卡未建”的半状态。
     */
    suspend fun releaseAliasAsCard(bookKey: String, internalId: String, alias: String): RaCardEntity {
        val words = classifier.snapshot()
        return database.withTransaction {
            val source = cardDao.cardByInternalId(internalId)
                ?.takeIf { it.bookKey == bookKey && it.status != "MERGED" }
                ?: error("原人物卡不存在")
            val sourceDocument = decode(source.cardDocumentJson) ?: error("原人物档案损坏")
            val normalized = CardAliasProjection.normalize(alias)
            val released = sourceDocument.base.aliases.firstOrNull {
                CardAliasProjection.normalize(it.value) == normalized
            } ?: error("该别名已不存在")
            val name = released.value.trim()
            require(name.isNotBlank()) { "别名不能为空" }
            require(CardAliasProjection.normalize(source.displayName) != normalized) { "别名与主名相同" }
            require(cardDao.cardsByName(bookKey, name).none {
                CardAliasProjection.normalize(it.displayName) == normalized
            }) { "已有同名人物卡" }

            val now = System.currentTimeMillis()
            val updatedDocument = sourceDocument.copy(
                base = sourceDocument.base.copy(
                    aliases = sourceDocument.base.aliases.filterNot {
                        CardAliasProjection.normalize(it.value) == normalized
                    },
                ),
            )
            cardDao.updateHead(
                source.internalId, source.displayName, source.roleType, source.gender, source.ageBand,
                encodeAliases(updatedDocument), updatedDocument.doubts.isNotEmpty(), encode(updatedDocument),
                source.lastChapter, source.currentChapter, source.appearanceCount, now,
            )
            cardDao.markUserEdited(source.internalId, now)

            overrides.setOverride(bookKey, internalId, "alias:$normalized", name, deleted = true, locked = true)
            val created = insertManual(words,false,bookKey, name, source.roleType, source.gender, source.ageBand,
                source.firstChapter, emptyList())
            val newId = created.internalId

            cardDao.insertChange(
                RaCardChangeEntity(
                    id = UUID.randomUUID().toString(), bookKey = bookKey,
                    internalCardId = internalId, chapterIndex = source.lastChapter,
                    op = "ALIAS_RELEASE", beforeJson = RaJsonCodec.encode(mapOf("alias" to name)),
                    afterJson = RaJsonCodec.encode(mapOf("removed" to name, "newCardId" to newId)),
                    reason = "释放别名「$name」为独立人物卡 ${created.cardId}", source = "user", createdAt = now,
                ),
            )
            cardDao.insertChange(
                RaCardChangeEntity(
                    id = UUID.randomUUID().toString(), bookKey = bookKey,
                    internalCardId = newId, chapterIndex = created.firstChapter,
                    op = "ALIAS_RELEASED", beforeJson = "{}",
                    afterJson = RaJsonCodec.encode(mapOf("displayName" to name, "sourceCardId" to internalId)),
                    reason = "由「${source.displayName}」释放别名创建", source = "user", createdAt = now,
                ),
            )
            database.raPlanADao.upsertEvent(
                io.legado.app.data.entities.readaloud.RaIdentityEventEntity(
                    id = "ev_${UUID.randomUUID()}", bookKey = bookKey, op = "SPLIT",
                    localId = internalId, sourceId = internalId, targetId = newId,
                    beforeJson = RaJsonCodec.encode(mapOf("alias" to name, "owner" to internalId)),
                    afterJson = RaJsonCodec.encode(mapOf("alias" to name, "newCard" to newId, "cardId" to created.cardId)),
                    source = "USER", reason = "释放别名为独立人物角色", createdAt = now,
                ),
            )
            created
        }
    }

    /** 手动新增人物卡（剧本页/旧 UI 入口）。 */
    suspend fun createCard(
        bookKey: String,
        displayName: String,
        roleType: String,
        gender: String,
        ageBand: String,
        chapterIndex: Int,
        aliases: List<String>,
        manualType: Boolean = false,
    ): RaCardEntity {
        val words = classifier.snapshot()
        return database.withTransaction {
            insertManual(words,manualType,bookKey,displayName,roleType,gender,ageBand,chapterIndex,aliases)
        }
    }

    private suspend fun insertManual(words: RoleWords, manualType: Boolean, bookKey: String, displayName: String,
        roleType: String, gender: String, ageBand: String, chapterIndex: Int, aliases: List<String>): RaCardEntity {
        require(gender == "男" || gender == "女") { "性别仅支持男、女" }
        val number = nextCardNumber(bookKey)
        rememberCardNumber(bookKey, number)
        val internalId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        require(aliases.none(words::banned)) { "不能添加禁用别名" }
        val cleanAliases = aliases.map { it.trim() }
            .filter { it.isNotEmpty() && it != displayName }
            .distinct()
            .map { CardFact(it, "用户手动添加") }
        val document = CardDesign.complete(CardDocument(
            base = io.legado.app.domain.model.readaloud.cards.CardBase(
                name = CardFact(displayName, "用户手动添加"),
                roleType = CardFact(roleType, "用户手动添加"),
                gender = CardFact(gender, "用户手动添加"),
                age = CardFact(ageBand, "用户手动添加"),
                aliases = cleanAliases,
            ),
            summary = io.legado.app.domain.model.readaloud.cards.CardText(""),
        ).classified(words,roleType.takeIf { manualType },null))
        val entity = RaCardEntity(
            internalId = internalId,
            bookKey = bookKey,
            cardId = io.legado.app.domain.model.readaloud.cards.CardIds.official(number),
            cardNumber = number,
            displayName = document.base.name.value,
            roleType = document.base.roleType.value,
            typeOrigin = document.classification,
            gender = gender,
            ageBand = ageBand,
            aliasesJson = encodeAliases(document),
            hasOpenDoubts = false,
            cardDocumentJson = encode(document),
            firstChapter = chapterIndex,
            lastChapter = chapterIndex,
            currentChapter = chapterIndex,
            appearanceCount = 1,
            userEdited = true,
            status = "ACTIVE",
            createdAt = now,
            updatedAt = now,
        )
        cardDao.insertCard(entity)
        if (manualType) overrides.setOverride(bookKey,internalId,"roleType",roleType,false,false)
        return entity
    }

    /** 手动合并：旧ID写入 redirect 并标记 MERGED，永不重用。 */
    suspend fun mergeCards(
        bookKey: String,
        fromInternalId: String,
        toInternalId: String,
        reason: String,
    ) = withContext(Dispatchers.IO) {
        database.withTransaction {
            if (fromInternalId == toInternalId) return@withTransaction
            val from = cardDao.cardByInternalId(fromInternalId) ?: return@withTransaction
            val to = cardDao.cardByInternalId(toInternalId) ?: return@withTransaction
            if (from.bookKey != bookKey || to.bookKey != bookKey) return@withTransaction
            val resolved = resolveInternal(bookKey, toInternalId) ?: toInternalId
            if (resolved == fromInternalId || cardDao.redirect(fromInternalId) != null) return@withTransaction
            cardDao.upsertRedirect(
                io.legado.app.data.entities.readaloud.RaCardRedirectEntity(
                    fromCardId = fromInternalId,
                    bookKey = bookKey,
                    toCardId = resolved,
                    reason = reason,
                    source = "user",
                    createdChapter = maxOf(from.lastChapter, to.lastChapter),
                    createdAt = System.currentTimeMillis(),
                ),
            )
            cardDao.updateStatus(fromInternalId, "MERGED", System.currentTimeMillis())
            recordChange(bookKey, resolved, maxOf(from.lastChapter, to.lastChapter), "MERGE_IN",
                "已合并角色：${from.displayName}（${from.cardId}）｜$reason")
        }
    }

    suspend fun unmerge(bookKey: String, internalId: String) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val card = cardDao.cardByInternalId(internalId) ?: return@withTransaction
            if (card.bookKey != bookKey) return@withTransaction
            val redirect = cardDao.redirect(internalId) ?: return@withTransaction
            if (redirect.bookKey != bookKey) return@withTransaction
            recordChange(bookKey, redirect.toCardId, redirect.createdChapter, "UNMERGE",
                "已撤销合并：${card.displayName}（${card.cardId}）｜${redirect.reason}")
            cardDao.deleteRedirect(bookKey, internalId)
            cardDao.updateStatus(internalId, "ACTIVE", System.currentTimeMillis())
            recordChange(bookKey, internalId, card.lastChapter, "UNMERGE", "撤销人物合并")
        }
    }

    suspend fun replaceAliases(bookKey: String, internalId: String, names: Collection<String>) =
        withContext(Dispatchers.IO) {
            val rules = classifier.snapshot()
            require(names.none(rules::banned)) { "不能添加禁用别名" }
            database.withTransaction {
                val card = cardDao.cardByInternalId(internalId)
                    ?.takeIf { it.bookKey == bookKey && it.status != "MERGED" } ?: return@withTransaction
                val document = decode(card.cardDocumentJson) ?: return@withTransaction
                require(card.roleType != "路人" || names.isEmpty()) { "路人不能添加别名" }
                val aliases = CardAliasProjection.visible(document.base.name.value, names)
                    .map { CardFact(it, "用户手动修改") }
                val updated = document.copy(base = document.base.copy(aliases = aliases))
                val now = System.currentTimeMillis()
                cardDao.updateHead(
                    internalId, card.displayName, card.roleType, card.gender, card.ageBand,
                    encodeAliases(updated), updated.doubts.isNotEmpty(), encode(updated),
                    card.lastChapter, card.currentChapter, card.appearanceCount, now,
                )
                cardDao.markUserEdited(internalId, now)
            }
        }

    // ---------------- 内部 ----------------

    private fun encodeAliases(document: CardDocument): String {
        val array = JSONArray()
        document.base.aliases.forEach { array.put(it.value) }
        return array.toString()
    }
}
