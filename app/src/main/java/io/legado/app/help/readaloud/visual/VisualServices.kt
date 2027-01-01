package io.legado.app.help.readaloud.visual

import android.app.Application
import androidx.room.withTransaction
import android.graphics.BitmapFactory
import java.io.File
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.net.Uri
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.CharacterCardRepository
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaVisualRepository
import io.legado.app.data.repository.VisualAssetStorage
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.cards.CardFact
import io.legado.app.utils.ChapterLabels
import io.legado.app.domain.model.readaloud.visual.EmotionBucket
import io.legado.app.help.readaloud.analysis.AiSpeechClient.ModelRef
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.UUID
import io.legado.app.help.readaloud.cardfirst.CardDesign
import io.legado.app.data.repository.RaBuildGenerationGate

/** Portrait generation, CG references and playback share this chapter boundary. */
internal data class PortraitPromptPlan(val text: String, val renderedSource: String)

internal fun singleSubjectPhrase(gender: String, ageBand: String): String {
    val age = ageBand.trim()
    val index = listOf("幼年", "少年", "青年", "中年", "老年").indexOf(age)
    return when (gender.trim()) {
        "女" -> listOf("年幼女孩", "十几岁少女", "年轻女子", "中年女性", "年长老妇").getOrNull(index) ?: "女性人物"
        "男" -> listOf("年幼男孩", "十几岁少年", "年轻男子", "中年男子", "年长老者").getOrNull(index) ?: "男性人物"
        else -> if (index >= 0) "${age}人物" else "单人角色"
    }
}

internal fun isNonHuman(card: RaCardEntity, doc: CardDocument?): Boolean {
    val bodyForm = doc?.base?.bodyForm
    if (bodyForm?.value == "非人形") return true
    if (bodyForm?.value == "人形" && bodyForm.reason != "默认人形") return false
    return card.roleType == "特殊"
}

internal fun broadStagePhrase(ageBand: String): String = when (ageBand.trim()) {
    "幼年", "少年" -> "幼年态"
    "老年" -> "衰老态"
    else -> "成熟态"
}

private fun List<CardFact>.visualValues(): List<String> = map { it.value.trim().replace(Regex("\\s+"), " ") }
    .filter { it.isNotBlank() && it != "无" }.distinct()

internal fun appearanceSummary(doc: CardDocument?): String = doc?.details?.appearance.orEmpty()
    .visualValues().sorted().joinToString("、")

// A possessed character's voice describes the speaker; it cannot establish the host body's age or sex.
private val borrowedBody = Regex("[（(][^）)]*(?:附身|夺舍|寄身|借体)[^）)]*[）)]")
private fun CardDocument?.borrowsBody() = borrowedBody.containsMatchIn(this?.base?.name?.value.orEmpty())

// Freeze comparable facts, not prose. The actual design and full request remain in the card and promptText.
private fun RaCardEntity.visualSummary(doc: CardDocument?) =
    if (isNonHuman(this, doc)) appearanceSummary(doc) else faceSummary(doc)

internal fun RaCardEntity.features(doc: CardDocument?, separator: String = "、"): String {
    val borrowed = doc.borrowsBody()
    val age = if (borrowed) "" else doc?.base?.age?.value ?: ageBand
    val looks = doc?.details?.appearance.orEmpty().visualValues()
    if (isNonHuman(this, doc)) {
        val identities = doc?.details?.identity.orEmpty().visualValues().take(2)
        return (identities + listOfNotNull(age.takeIf(String::isNotBlank)?.let(::broadStagePhrase)) + looks).joinToString(separator)
    }
    val sex = if (borrowed) "" else doc?.base?.gender?.value ?: gender
    return listOf(singleSubjectPhrase(sex, age), looks.joinToString("、")).filter(String::isNotBlank).joinToString(separator)
}

private val faceWords = setOf("眼", "目", "眸", "瞳", "眉", "额", "口", "唇", "嘴", "发", "毛", "脸", "鼻", "耳", "面", "颊", "颧", "颌", "下巴", "疤", "痣", "纹", "妆", "胡", "须", "鬓", "刘海", "寸头", "光头", "眼镜", "伤", "血")
private val nonFacial = Regex("衣|裙|裤|鞋|袍|披风|甲胄|铠甲|银甲|穿着|身穿|身披|常服|服饰|围巾|手持|手握|佩戴|背包|项链|耳环|耳坠|袖口|领口|胸口|伤口在手|门口|外套|手表|持剑|武器|头盔|发簪|发带")
private fun String.traits() = split('，', '、', '；', '。', ',', ';', '与', '及', '\n').map { it.trim() }
    .filter { it.isNotEmpty() && !nonFacial.containsMatchIn(it) }

private val factLabel = Regex("""(?:^|(?<=[，。！？；、,;.!?\n\r]))\s*(?:(?:神态气质|性格|神态|气质|身份|物种|外貌)\s*[:：]\s*)+""")

private fun String.portraitParts(animal: Boolean) = CardDesign.validPortrait(factLabel.replace(this, ""), animal)
    .split('，').filter(String::isNotBlank)

// Split mixed facts before cleaning so “银色长发与蓝色外套” keeps the hair, not a change-log label.
private fun String.portraitTraits(animal: Boolean): List<String> {
    val parts = if (animal) listOf(this) else CardDesign.withoutAnnotations(this).traits()
    return parts.flatMap { it.portraitParts(animal) }
        .filter { part -> animal || faceWords.any(part::contains) }.distinct()
}

/** 只比较外貌栏的面部片段。顺序与重复标点不触发演进。 */
internal fun faceSummary(doc: CardDocument?): String = doc?.details?.appearance.orEmpty()
    .flatMap { it.value.portraitTraits(false) }.distinct().sorted().joinToString("、")

private const val HEADSHOT = "构图规范：1K 方形纯大头照，面部特写肖像，正面微侧四分之三角度，仅头部入画，脸型、五官、发型与神情清晰居中，前侧柔和漫射光照亮面部骨相与发丝，干净柔焦纯色背景，无肩部衣着，单人，无边框无文字无水印。"

private fun RaCardEntity.subjectName() = ChapterLabels.stripPasserbySuffix(displayName)
    .substringBefore('(').substringBefore('（').trim().takeUnless { it.equals("null", true) }.orEmpty()

internal fun RaCardEntity.subjectPrefix(animal: Boolean): String = if (animal) {
    "单一主体，画面仅此一个主体" + subjectName().let { if (it.isBlank()) "" else "：$it" }
} else "单人主体，画面仅此一人"

/** The preview includes the current subject. Store only the user's description, not that generated header. */
internal fun portraitBody(text: String, prefix: String): String {
    val value = text.trim()
    if (!value.startsWith(prefix)) return value
    val tail = value.substring(prefix.length)
    if (tail.isEmpty()) return ""
    if (tail.startsWith('，')) return tail.drop(1)
    if (tail.startsWith('（') && tail.contains('）')) {
        val identity = tail.substringAfter('（').substringBefore('）')
        return listOf(identity, tail.substringAfter('）').removePrefix("，")).filter(String::isNotBlank).joinToString("，")
    }
    return value
}

/** Pure projection of this snapshot. Never write the result into the document or borrow a future version. */
internal fun portraitAggregatePreview(card: RaCardEntity, doc: CardDocument?): PortraitPromptPlan {
    val animal = isNonHuman(card, doc)
    val prefix = card.subjectPrefix(animal)
    fun fallback() = PortraitPromptPlan(if (animal) "$prefix，保持主体原有形态" else "$prefix，人形主体", CardDesign.FALLBACK)
    if (doc.borrowsBody() || doc?.portraitSource == CardDesign.USER && doc.portraitDesign.isBlank()) return fallback()
    val age = doc?.base?.age?.value ?: card.ageBand
    val gender = doc?.base?.gender?.value ?: card.gender
    val profile = if (animal) age.takeIf(String::isNotBlank)?.let(::broadStagePhrase).orEmpty()
        else singleSubjectPhrase(gender, age).takeUnless { it == "单人角色" }.orEmpty()
    // Deduplicate atoms, not whole fields, before applying the two-item cap or adding labels.
    val used = mutableSetOf(card.subjectName(), profile)
    fun fields(items: List<CardFact>?) = items.orEmpty().flatMap { it.value.portraitParts(animal) }
        .distinct().filterNot(used::contains).take(2).also { used.addAll(it) }.joinToString("、")
    val identity = if (animal) fields(doc?.details?.identity) else ""
    val appearance = doc?.details?.appearance.orEmpty().flatMap { it.value.portraitTraits(animal) }
        .filter(used::add).joinToString(if (animal) "、" else "，")
    val temperament = fields(doc?.details?.personality)
    if (appearance.isEmpty() && temperament.isEmpty() && profile.isBlank() && identity.isBlank()) return fallback()
    val text = buildList {
        if (animal) {
            add(if (identity.isBlank()) prefix else "$prefix（$identity）")
            if (profile.isNotBlank()) add(profile)
        } else {
            add(prefix)
            add(profile.ifBlank { "人形主体" })
        }
        if (appearance.isNotBlank()) add(appearance)
        if (temperament.isNotBlank()) add("神态气质：$temperament")
    }.joinToString("，")
    return PortraitPromptPlan(text, CardDesign.LOCAL_AGG)
}

internal fun headPromptPlan(card: RaCardEntity, doc: CardDocument?, style: RaVisualRepository.EffectiveStyle,
    emotion: String? = null, evolvedAppearance: String? = null): PortraitPromptPlan {
    val animal = isNonHuman(card, doc)
    val era = CardDesign.cleanContext(style.row?.eraNote.orEmpty())
    val art = CardDesign.cleanContext(style.card.artPrompt)
    val manual = doc?.portraitSource == CardDesign.USER
    val evolved = evolvedAppearance?.takeUnless { manual || doc.borrowsBody() }?.portraitTraits(animal).orEmpty()
    val prefix = card.subjectPrefix(animal)
    val provided = evolved.joinToString("，").ifBlank {
        CardDesign.validPortrait(portraitBody(doc?.portraitDesign.orEmpty(), prefix), animal)
    }
    val plan = if (provided.isBlank() || provided == prefix) portraitAggregatePreview(card, doc) else PortraitPromptPlan(
        "$prefix，$provided",
        if (manual) CardDesign.USER else CardDesign.MODEL,
    )
    val subject = plan.text
    val text = CardDesign.joinPromptSegments(subject,
        emotion?.takeUnless { it.isBlank() || it == "平静" }?.let { if (animal) "神态：$it" else "表情：$it" }.orEmpty(),
        if (era.isBlank()) "" else "时代背景：$era", if (art.isBlank()) "" else "画风要求：$art",
        if (animal) "构图规范：1K 方形主体特写，主体清晰居中展现形态、材质与神态细节，前侧柔和漫射光，干净柔焦纯色背景，无边框无文字无多余物体" else HEADSHOT)
    return plan.copy(text = text)
}

internal fun headPrompt(card: RaCardEntity, doc: CardDocument?, style: RaVisualRepository.EffectiveStyle,
    emotion: String? = null, evolvedAppearance: String? = null): String =
    headPromptPlan(card, doc, style, emotion, evolvedAppearance).text

class PortraitVisualService(
    private val app:Application, private val database:AppDatabase, private val cards:CharacterCardRepository,
    private val visual:RaVisualRepository, private val storage:VisualAssetStorage, private val styles:VisualStyleStore,
    private val models:AiModelRepository, private val scheduler:ImageSynthScheduler,
    private val gate: RaBuildGenerationGate,
) {
    private fun eraFromPrompt(prompt: String): String = Regex("(?:^|。)时代背景：([^。]*)")
        .find(prompt)?.groupValues?.getOrNull(1)?.let(CardDesign::cleanContext).orEmpty()

    private fun normalizedSnapshotPrompt(prompt: String, card: RaCardEntity, doc: CardDocument?): String {
        val nameStable = if (isNonHuman(card, doc)) prompt.replaceFirst(
            Regex("单一主体，画面仅此一个主体：[^（，。]+"), "单一主体，画面仅此一个主体：<主体>",
        ) else prompt
        return nameStable.replace(Regex("[\\p{Punct}\\p{P}\\p{Z}\\s]+"), "")
    }

    private fun promptMatchesSnapshot(row: RaVisualAssetEntity, card: RaCardEntity, doc: CardDocument?,
        style: RaVisualRepository.EffectiveStyle): Boolean {
        val emotion = row.emotionBucket.takeUnless { it == "平静" }
        // Compare the same template used for generation. Non-human names also occur
        // after the evolution/emotion preamble, not only at the start of a base prompt.
        val expected = if (row.kind == "portrait_appearance")
            appearancePrompt(card, doc, style, row.changeSummary) else headPrompt(card, doc, style, emotion)
        val actualText = normalizedSnapshotPrompt(row.promptText, card, doc)
        val expectedText = normalizedSnapshotPrompt(expected, card, doc)
        return when (row.kind) {
            "portrait_base", "portrait_appearance" -> actualText == expectedText
            "portrait_emotion" -> expectedText.isNotBlank() && actualText.endsWith(expectedText)
            else -> false
        }
    }

    /**
     * Only return reference images that belong to the chapter's current visual snapshot.
     * Historical AI portraits remain available to the gallery, but cannot resurrect an old face/style.
     */
    internal suspend fun compatibleAnchors(
        owner: String, chapter: Int, card: RaCardEntity, doc: CardDocument?,
        style: RaVisualRepository.EffectiveStyle, all: List<RaVisualAssetEntity>,
    ): List<RaVisualAssetEntity> {
        val candidates = all.filter { row ->
            row.internalCardId == owner && row.status in setOf("READY", "PENDING", "GENERATING") &&
                row.filePath.isNotBlank().let { hasPath -> hasPath || row.status != "READY" } &&
                row.effectiveChapter <= chapter && (row.kind == "portrait_base" || row.kind == "portrait_appearance" || row.kind == "portrait_emotion")
        }.filter { row -> row.status != "READY" || storage.readAsReferenceJpeg(row.filePath) != null }
            .sortedWith(compareByDescending<RaVisualAssetEntity> { it.kind == "portrait_appearance" }
                .thenByDescending { it.effectiveChapter }.thenByDescending { it.appearanceVersion })
        val era = CardDesign.cleanContext(style.row?.eraNote.orEmpty())
        fun common(row: RaVisualAssetEntity) = row.source == "user" ||
            row.styleCardId == style.card.id && (eraFromPrompt(row.promptText) == era ||
                row.status in setOf("PENDING", "GENERATING") && row.promptText.isBlank()) &&
                (row.status != "READY" || promptMatchesSnapshot(row, card, doc, style))
        val currentSummary = card.visualSummary(doc)
        val accepted = mutableListOf<RaVisualAssetEntity>()
        for (row in candidates) {
            if (row.source == "user") {
                accepted += row
                continue
            }
            if (!common(row)) continue
            when (row.kind) {
                "portrait_base" -> if (row.status != "READY" || CardDesign.key(row.changeSummary) == CardDesign.key(currentSummary)) accepted += row
                "portrait_appearance" -> {
                    val parentId = row.referenceAssetId ?: continue
                    // A deliberately generated current snapshot may evolve from an older face/style.
                    // The parent must still exist at that point in history; it need not itself match today's face.
                    if (row.changeSummary.isNotBlank() && candidates.any {
                            it.id == parentId && it.id != row.id && it.kind != "portrait_emotion" &&
                                it.status == "READY" && it.effectiveChapter <= row.effectiveChapter
                        }) accepted += row
                }
            }
        }
        val acceptedAnchorIds = accepted.filter { it.kind != "portrait_emotion" }.mapTo(hashSetOf()) { it.id }
        candidates.filter { it.kind == "portrait_emotion" && it.referenceAssetId in acceptedAnchorIds && common(it) }
            .forEach(accepted::add)
        return accepted.sortedWith(compareByDescending<RaVisualAssetEntity> { it.kind == "portrait_appearance" }
            .thenByDescending { it.effectiveChapter }.thenByDescending { it.appearanceVersion })
    }

    /** Resolve a displayable frame without scheduling generation or changing the character card. */
    suspend fun theaterPortrait(book: String, chapter: Int, character: String, bucket: EmotionBucket): String {
        val owner = resolvePortraitOwnerCardId(book, character, chapter)
        val all = visual.assetsOfBook(book).filter { it.internalCardId == owner }
        val head = database.characterCardDao.cardByInternalId(owner) ?: return ""
        val card = visual.atChapter(head, chapter)
        val doc = cards.decode(card.cardDocumentJson)
        val style = visual.effectiveStyleForChapter(book, chapter)
        val anchors = compatibleAnchors(owner, chapter, card, doc, style, all)
        val expressions = anchors.filter { it.kind == "portrait_emotion" }
        fun readable(path: String) = path.takeIf(String::isNotBlank)?.let(visual::displayImagePath)
            ?.takeIf { File(it).isFile }
        val anchor = anchors.firstOrNull { it.kind != "portrait_emotion" && readable(it.filePath) != null }
        if (anchor != null) {
            if (bucket != EmotionBucket.平静) {
                expressions.firstOrNull {
                    it.appearanceVersion == anchor.appearanceVersion && it.emotionBucket == bucket.name
                }?.filePath?.let(::readable)?.let { return it }
            }
            return visual.displayImagePath(anchor.filePath)
        }
        // A card field is not a snapshot: never let it revive a stale AI image rejected above.
        if (all.any { it.kind == "portrait_base" && it.source != "user" }) return ""
        return head.portraitPath.takeIf { head.userEdited }?.let(::readable) ?: visual.userPortrait(book, owner)
    }

    private fun stable(book:String,card:String,suffix:String)="va_${book}_${card}_${suffix}".replace(Regex("[^A-Za-z0-9_-]"),"_").take(230)
    private fun fileKey(id:String)=id.replace(Regex("[^A-Za-z0-9_-]"),"_").take(180)
    private fun emotionKey(bucket:String)=MessageDigest.getInstance("SHA-256").digest(bucket.toByteArray()).take(8).joinToString(""){"%02x".format(it)}

    /** 同形态继续共享本体头像；人形和非人形可以共用声音，不能共用参考图。 */
    suspend fun resolvePortraitOwnerCardId(bookKey: String, internalCardId: String, chapter: Int? = null): String {
        val resolved = cards.resolveInternal(bookKey, internalCardId) ?: return internalCardId
        val rows = cards.allCards(bookKey)
        val head = rows.firstOrNull { it.internalId == resolved } ?: return resolved
        if (visual.assetsOfBook(bookKey).any { it.internalCardId == resolved && it.kind == "portrait_base" && (it.source == "user" || chapter != null && it.effectiveChapter <= chapter) }) return resolved
        if (head.userEdited && head.portraitPath.isNotBlank() && File(visual.displayImagePath(head.portraitPath)).isFile) return resolved
        val card = if (chapter == null) head else visual.atChapter(head, chapter)
        val doc = cards.decode(card.cardDocumentJson)
        suspend fun compatibleOwner(candidate: RaCardEntity): String {
            val other = if (chapter == null) candidate else visual.atChapter(candidate, chapter)
            if ((card.roleType == "特殊") != (other.roleType == "特殊")) return resolved
            return if (isNonHuman(card, doc) == isNonHuman(other, cards.decode(other.cardDocumentJson))) {
                other.internalId
            } else resolved
        }
        for (id in listOfNotNull(database.characterCardDao.voice(resolved)?.voiceFromCardId, doc?.voiceFrom).distinct()) {
            if (id.isBlank()) continue
            val owner = cards.resolveInternal(bookKey, id)?.takeIf { it != resolved } ?: continue
            rows.firstOrNull { it.internalId == owner }?.let { return compatibleOwner(it) }
        }
        if ('(' in card.displayName || '（' in card.displayName) {
            cards.linksOfCard(bookKey, resolved).flatMap { listOf(it.lowCardId, it.highCardId) }
                .filter { it != resolved }.mapNotNull { cards.resolveInternal(bookKey, it) }
                .mapNotNull { id -> rows.firstOrNull { it.internalId == id } }
                .filter { it.cardNumber < card.cardNumber }.minByOrNull { it.cardNumber }
                ?.let { return compatibleOwner(it) }
        }
        return resolved
    }

    private data class Ticket(
        val snapshot: RaVisualRepository.PortraitSnapshot, val generation: Long, val manual: Boolean,
        val mode: String, val passerby: String, val modelRevision: String,
    ) {
        val actor get() = snapshot.card.internalId
        val book get() = snapshot.card.bookKey
        val chapter get() = snapshot.chapter
        val style get() = snapshot.style
    }

    private suspend fun ticket(book: String, source: String?, chapter: Int, actor: String, manual: Boolean,
        generation: Long = gate.generation()): Ticket {
        check(gate.isCurrent(book, generation)) { "书籍资产已变更，请重试" }
        val cfg = styles.load()
        if (!manual) check(cfg.autoPortraitGenEnabled) { "自动生成已关闭" }
        val ready = visual.portraitSnapshot(book, source ?: visual.sourceFor(book, chapter), chapter, actor)
        if (!manual && ready.card.roleType == "路人") check(cfg.passerbyPortraitMode != "off") { "已关闭路人头像" }
        val revision = models.load().configRevision
        check(models.queueRefs("synthPortrait").isNotEmpty()) { "请先分配人物生图模型" }
        return Ticket(ready, generation, manual, cfg.autoPortraitMode, cfg.passerbyPortraitMode, revision)
    }

    private suspend fun Ticket.verify() {
        val current = ticket(book, snapshot.source, chapter, actor, manual, generation)
        check(current == this) { "本章规划、声画设置或人物资料已变更" }
    }

    private fun key(row: RaVisualAssetEntity) = "${row.bookKey}|${row.effectiveChapter}|portrait|${row.id}"

    suspend fun scheduleChapter(book: String, chapter: Int, characterIds: List<String>,
        emotionTags: Map<String, List<String>> = emptyMap(), priority: ImageTaskPriority = ImageTaskPriority.P2_CHAPTER,
        source: String? = null, generation: Long = gate.generation()) {
        val manual = priority == ImageTaskPriority.P0_MANUAL
        for (id in characterIds.distinct()) {
            val t = try { ticket(book, source, chapter, id, manual, generation) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: IllegalStateException) { if (manual) throw e else continue }
            val card = t.snapshot.card
            val doc = cards.decode(card.cardDocumentJson) ?: continue
            val all = visual.assetsOfBook(book).filter { it.internalCardId == id }
            val root = all.firstOrNull { it.kind == "portrait_base" }
            if (root != null && root.source != "user" && root.effectiveChapter > chapter) continue
            val buckets = if ((!manual && (t.mode == "base_only" || t.snapshot.emotions.isEmpty())) || card.roleType == "特殊") emptyList() else
                (emotionTags[id] ?: t.snapshot.emotions).map { EmotionBucket.classify(it).name }.distinct()
            val single = card.roleType == "路人" && t.passerby == "dialogue" && buckets.size == 1
            val userPath = card.portraitPath.takeIf { card.userEdited && root == null && it.isNotBlank() }
                ?.let(visual::displayImagePath)?.takeIf { File(it).isFile }
            val eligible = compatibleAnchors(id, chapter, card, doc, t.style, all)
            // Pending rows are work items, not usable image anchors. Let the root row fall
            // through to submit() so a cleared/deleted file can be generated again.
            val anchor = eligible.firstOrNull { it.kind != "portrait_emotion" && it.status == "READY" }
                ?: userPath?.let { ensureUserBase(book,chapter,card,t.style,it) }
            // Completion may enqueue expressions, never another paid base/evolution.
            // Re-read the ticket because publishing the base can update the card's portraitPath.
            val expressions = !single && !(card.roleType == "路人" && t.passerby == "single")
            val afterAnchor: suspend () -> Unit = after@{
                if (!expressions || buckets.none { it != "平静" } || !gate.isCurrent(book, generation)) return@after
                val now = ticket(book, t.snapshot.source, chapter, id, manual, generation)
                val published = card.copy(portraitPath = now.snapshot.card.portraitPath, updatedAt = now.snapshot.card.updatedAt)
                if (now != t.copy(snapshot = t.snapshot.copy(card = published))) return@after
                val current = compatibleAnchors(id, chapter, now.snapshot.card, doc, now.style, visual.assetsOfBook(book))
                    .firstOrNull { it.kind != "portrait_emotion" && it.status == "READY" } ?: return@after
                queueExpressions(now, current, buckets, priority)
            }
            if (anchor == null) {
                val historicalAnchor = all.filter {
                    it.source != "user" && it.status == "READY" && it.filePath.isNotBlank() &&
                        it.effectiveChapter <= chapter && it.kind in setOf("portrait_base", "portrait_appearance")
                }.filter { storage.readAsReferenceJpeg(it.filePath) != null }
                    .maxWithOrNull(compareBy<RaVisualAssetEntity> { it.effectiveChapter }.thenBy { it.appearanceVersion })
                val change = historicalAnchor?.let { appearanceChange(t, it, doc) }
                val era = CardDesign.cleanContext(t.style.row?.eraNote.orEmpty())
                val styleChanged = historicalAnchor != null && (historicalAnchor.styleCardId != t.style.card.id ||
                    eraFromPrompt(historicalAnchor.promptText) != era)
                val snapshotChanged = historicalAnchor != null && !promptMatchesSnapshot(historicalAnchor, card, doc, t.style)
                if (historicalAnchor != null && (change != null || snapshotChanged) && card.roleType != "特殊") {
                    val previous = all.firstOrNull { it.kind == "portrait_appearance" && it.effectiveChapter == chapter }
                    if (previous?.status == "FAILED" && !manual) continue
                    // Reuse an unfinished/failed chapter row; allocate a new immutable version only after an older READY row is stale.
                    val retryable = previous?.takeIf { it.status in setOf("PENDING", "GENERATING", "FAILED") }
                    val version = retryable?.appearanceVersion ?: (all.maxOfOrNull { it.appearanceVersion } ?: 0) + 1
                    val reason = change ?: if (styleChanged) "时代背景或画风更新 · ${visual.chapterLabel(book, chapter)}"
                        else "当前头像描述更新 · ${visual.chapterLabel(book, chapter)}"
                    val prompt = appearancePrompt(card, doc, t.style, reason)
                    val row = retryable?.copy(styleCardId = t.style.card.id, changeSummary = reason,
                        referenceAssetId = historicalAnchor.id, promptText = prompt)
                        ?: RaVisualAssetEntity(stable(book,id,"appearance_v$version"),book,"portrait_appearance",id,version,chapter,
                            styleCardId = t.style.card.id, changeSummary = reason, referenceAssetId = historicalAnchor.id,
                            promptText = prompt)
                    submit(t, row, priority, historicalAnchor, afterAnchor)
                    continue
                }
                if (root?.status == "FAILED" && !manual || root?.source == "user" || root?.status == "READY" ||
                    root?.status == "GENERATING") continue
                val portraitPlan = headPromptPlan(card, doc, t.style, buckets.singleOrNull()?.takeIf { single })
                val prompt = portraitPlan.text
                val row = root ?: RaVisualAssetEntity(stable(book,id,"base"),book,"portrait_base",id,0,chapter,
                    if (single) buckets.single() else "平静",t.style.card.id, changeSummary = card.visualSummary(doc), promptText = prompt)
                if (row.effectiveChapter == chapter) submit(t, row.copy(promptText = prompt, styleCardId = t.style.card.id,
                    changeSummary = card.visualSummary(doc)), priority, null, afterAnchor, renderedSource = portraitPlan.renderedSource)
                continue
            }
            if (anchor.effectiveChapter < chapter && card.roleType != "特殊") {
                val change = appearanceChange(t, anchor, doc)
                if (change != null) {
                    val previous = all.firstOrNull { it.kind == "portrait_appearance" && it.effectiveChapter == chapter }
                    if (previous?.status == "FAILED" && !manual) continue
                    val retryable = previous?.takeIf { it.status in setOf("PENDING", "GENERATING", "FAILED") }
                    val version = retryable?.appearanceVersion ?: (all.maxOfOrNull { it.appearanceVersion } ?: 0) + 1
                    val row = retryable?.copy(styleCardId = t.style.card.id, changeSummary = change,
                        referenceAssetId = anchor.id, promptText = appearancePrompt(card, doc, t.style, change))
                        ?: RaVisualAssetEntity(stable(book,id,"appearance_v$version"),book,"portrait_appearance",id,version,chapter,
                            styleCardId = t.style.card.id, changeSummary = change, referenceAssetId = anchor.id,
                            promptText = appearancePrompt(card, doc, t.style, change))
                    submit(t, row, priority, anchor, afterAnchor)
                    continue
                }
            }
            if (expressions)
                queueExpressions(t, anchor, buckets, priority)
        }
    }

    private fun appearancePrompt(card: RaCardEntity, doc: CardDocument?, style: RaVisualRepository.EffectiveStyle,
        change: String): String {
        val animal = isNonHuman(card, doc)
        if (change.startsWith("时代背景或画风更新") || change.startsWith("当前头像描述更新")) {
            return CardDesign.joinPromptSegments(
                if (animal) "保持参考图主体身份与当前形态，按当前时代背景和画风重新生成"
                else "保持参考图人脸身份与当前外貌，按当前时代背景和画风重新生成",
                headPrompt(card, doc, style),
            )
        }
        // changeSummary is audit text (operation, chapter and slice), never a drawable description.
        val description = doc?.details?.appearance.orEmpty().joinToString("，") { it.value }
        return CardDesign.joinPromptSegments(if (animal) "保持参考图中的同一主体身份，仅调整外观变化" else "保持参考图人脸身份，仅调整面部特征",
            headPrompt(card, doc, style, evolvedAppearance = description))
    }

    private suspend fun appearanceChange(t: Ticket, anchor: RaVisualAssetEntity, doc: CardDocument): String? {
        val previous = visual.cardVersion(t.book, t.actor, anchor.effectiveChapter)?.let { cards.decode(it.cardDocumentJson) }
            ?: if (t.snapshot.card.userEdited) doc.copy(details = doc.details.copy(appearance = anchor.changeSummary
                .split('、').filter(String::isNotBlank).map { CardFact(it, "手动基准图") })) else return null
        val animal = isNonHuman(t.snapshot.card, doc)
        fun stableFact(text: String) = CardDesign.key(text).replace("头发", "发").replace("黑色", "黑").replace("银色", "银")
            .replace("眼睛", "眼").replace("双目", "眼").replace("双眼", "眼").replace("疤痕", "疤").replace("一道", "").replace("有", "")
        fun traits(d: CardDocument) = d.details.appearance.flatMap { fact ->
            fact.value.portraitTraits(animal).filter { s ->
                listOf("暂时", "此刻", "一时", "染血", "神情", "表情", "眼神", "笑容", "化妆").none(s::contains)
            }.map { it to fact.refs }
        }.associateBy { stableFact(it.first) }
        val old = traits(previous); val new = traits(doc)
        if (old.keys == new.keys) return null
        val added = (new.keys - old.keys).mapNotNull(new::get)
        val removed = (old.keys - new.keys).mapNotNull(old::get)
        val refs = added.flatMap { it.second }.toMutableList()
        if (removed.isNotEmpty()) cards.changesOfCard(t.book, t.actor).filter { it.op == "UPDATE" &&
            it.chapterIndex in (anchor.effectiveChapter + 1)..t.chapter && removed.any { item -> "移除外貌：${item.first}" in it.reason } }
            .forEach { row -> refs += RaJsonCodec.decode<List<io.legado.app.domain.model.readaloud.cards.CardRef>>(row.refsJson) }
        val proof = refs.distinct().firstOrNull { ref ->
            val batch = database.chapterCardDao.get(ref.bookKey,ref.sourceKey,ref.chapterIndex,ref.contentHash)
            ref.bookKey == t.book && ref.chapterIndex in (anchor.effectiveChapter + 1)..t.chapter && batch?.status == "CARDS_READY" &&
                database.chapterCardDao.slice(ref.bookKey, ref.ownerId, ref.sliceNo)?.let { row ->
                    row.contentHash == ref.contentHash && row.bookKey == t.book && row.chapterIndex == ref.chapterIndex &&
                        (added + removed).any { (text, _) -> text.filter { it in row.text }.toSet().size >= 2 }
                } == true
        } ?: return null
        val delta = (removed.map { "移除${it.first}" } + added.map { "新增${it.first}" }).joinToString("，")
        return "$delta · ${visual.chapterLabel(t.book, proof.chapterIndex)} [${proof.sliceNo}]"
    }

    private suspend fun queueExpressions(t: Ticket, anchor: RaVisualAssetEntity, buckets: List<String>, priority: ImageTaskPriority): Int {
        val card = t.snapshot.card
        if (card.roleType == "特殊") return 0
        val doc = cards.decode(card.cardDocumentJson)
        val animal = isNonHuman(card, doc)
        var queued = 0
        for (bucket in buckets.distinct().filterNot { it == "平静" }) {
            val id = stable(t.book,t.actor,"emotion_${emotionKey(bucket)}_v${anchor.appearanceVersion}")
            val old = visual.asset(id)
            if (old?.source == "user" || old?.status in setOf("READY", "GENERATING") || old?.status == "FAILED" && !t.manual) continue
            val prompt = CardDesign.joinPromptSegments(if (animal) "保持参考图中的同一主体、品种形态与外观材质特征，只调整眼神、神态与情绪氛围" else
                "保持参考图中的同一人物、五官与发型，只调整面部表情与眼神氛围", headPrompt(card, doc, t.style, bucket))
            val row = RaVisualAssetEntity(id,t.book,"portrait_emotion",t.actor,anchor.appearanceVersion,t.chapter,bucket,
                t.style.card.id,promptText = prompt, referenceAssetId = anchor.id)
            if (submit(t, row, priority, anchor)) queued++
        }
        return queued
    }

    suspend fun generateBasePortraitNow(bookKey: String, internalCardId: String, chapter: Int? = null, source: String? = null): Result<String> = runCatching {
        val target = requireNotNull(chapter) { "请先选择目标章节" }
        val t = ticket(bookKey, source, target, internalCardId, true)
        val card = t.snapshot.card
        val doc = cards.decode(card.cardDocumentJson)
        val old = visual.assetsOfBook(bookKey).firstOrNull { it.internalCardId == internalCardId && it.kind == "portrait_base" }
        check(old == null || old.effectiveChapter == target || old.source == "user") { "请在${visual.chapterLabel(bookKey, old!!.effectiveChapter)}重绘原基准图" }
        val id = old?.id ?: stable(bookKey, internalCardId, "base")
        val row = RaVisualAssetEntity(id, bookKey, "portrait_base", internalCardId, effectiveChapter = target,
            styleCardId = t.style.card.id, changeSummary = card.visualSummary(doc), promptText = headPrompt(card, doc, t.style))
        check(submit(t, row, ImageTaskPriority.P0_MANUAL, null, redraw = true)) { "未能提交大头照任务" }
        id
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun generateEmotionPortraitsNow(bookKey: String, internalCardId: String, chapter: Int? = null, source: String? = null): Result<Int> = runCatching {
        val target = requireNotNull(chapter) { "请先选择目标章节" }
        val t = ticket(bookKey, source, target, internalCardId, true)
        check(t.snapshot.card.roleType != "特殊") { "特殊角色仅生成基准图" }
        val row = compatibleAnchors(internalCardId, target, t.snapshot.card, cards.decode(t.snapshot.card.cardDocumentJson),
            t.style, visual.assetsOfBook(bookKey)).firstOrNull { it.kind != "portrait_emotion" }
            ?: t.snapshot.card.portraitPath.takeIf { t.snapshot.card.userEdited && it.isNotBlank() && File(visual.displayImagePath(it)).isFile }
                ?.let { ensureUserBase(bookKey, target, t.snapshot.card, t.style, visual.displayImagePath(it)) }
        val base = requireNotNull(row?.takeIf { File(storage.displayPath(it.filePath)).isFile }) { "请先生成或上传基准大头照" }
        val buckets = t.snapshot.emotions.map { EmotionBucket.classify(it).name }.distinct().filterNot { it == "平静" }
            .ifEmpty { listOf("开心", "愤怒", "难过", "惊讶") }
        queueExpressions(t, base, buckets, ImageTaskPriority.P0_MANUAL)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun evolveAppearance(book: String, cardId: String, changeSummary: String, chapter: Int, source: String? = null): String {
        val t = ticket(book, source, chapter, cardId, true)
        val doc = requireNotNull(cards.decode(t.snapshot.card.cardDocumentJson))
        val all = visual.assetsOfBook(book).filter { it.internalCardId == cardId }
        val eligible = compatibleAnchors(cardId, chapter, t.snapshot.card, doc, t.style, all)
            .filter { it.kind != "portrait_emotion" && it.status == "READY" }
        val era = CardDesign.cleanContext(t.style.row?.eraNote.orEmpty())
        // The old face is never a current display/CG anchor. For an evolution only, validate
        // it against its own dated card, and require the target style and era to match too.
        val current = eligible.firstOrNull() ?: run {
            val head = requireNotNull(database.characterCardDao.cardByInternalId(cardId))
            val dated = all.filter { row ->
                row.status == "READY" && row.effectiveChapter < chapter && row.styleCardId == t.style.card.id &&
                    row.kind in setOf("portrait_base", "portrait_appearance") && eraFromPrompt(row.promptText) == era
            }.sortedWith(compareByDescending<RaVisualAssetEntity> { it.effectiveChapter }.thenByDescending { it.appearanceVersion })
            dated.firstOrNull { row ->
                val prior = visual.atChapter(head, row.effectiveChapter)
                val priorDoc = cards.decode(prior.cardDocumentJson)
                isNonHuman(prior, priorDoc) == isNonHuman(t.snapshot.card, doc) &&
                    compatibleAnchors(cardId, row.effectiveChapter, prior, priorDoc, t.style, all).any { it.id == row.id }
            }
        } ?: error("本章没有可用且适配的参考图")
        val change = appearanceChange(t, current, doc) ?: error("本章没有可核实的外貌变化")
        val version = all.maxOfOrNull { it.appearanceVersion }?.plus(1) ?: 1
        val row = RaVisualAssetEntity(stable(book, cardId, "appearance_v$version"), book, "portrait_appearance", cardId, version, chapter,
            styleCardId = t.style.card.id, changeSummary = change, promptText = appearancePrompt(t.snapshot.card, doc, t.style, change), referenceAssetId = current.id)
        check(changeSummary.isNotBlank() && submit(t, row, ImageTaskPriority.P0_MANUAL, current)) { "无法生成演进图" }
        return row.id
    }

    suspend fun regenerateAsset(id: String, prompt: String? = null, source: String? = null) {
        val old = visual.asset(id) ?: error("立绘记录不存在")
        require(old.source != "user") { "用户图片不可重画" }
        val t = ticket(old.bookKey, source, old.effectiveChapter, old.internalCardId, true)
        val card = t.snapshot.card
        val doc = requireNotNull(cards.decode(card.cardDocumentJson))
        val next = prompt?.takeIf { it.isNotBlank() && it != old.promptText } ?: when (old.kind) {
            "portrait_base" -> headPrompt(card, doc, t.style, old.emotionBucket.takeUnless { it == "平静" })
            "portrait_appearance" -> appearancePrompt(card, doc, t.style, old.changeSummary)
            else -> old.promptText
        }
        val parent = old.referenceAssetId?.let { visual.asset(it) }
        require(old.kind == "portrait_base" || parent?.status == "READY" && parent.effectiveChapter <= t.chapter && parent.internalCardId == t.actor) { "参考大头照尚未就绪" }
        val row = old.copy(promptText = next, styleCardId = t.style.card.id, changeSummary = if (old.kind == "portrait_base") card.visualSummary(doc) else old.changeSummary)
        check(submit(t, row, ImageTaskPriority.P0_MANUAL, parent, redraw = true)) { "未能提交重画任务" }
    }

    suspend fun replaceAssetFromUri(id:String,uri:Uri) {
        val row=visual.asset(id)?:error("立绘记录不存在")
        scheduler.cancelTask("${row.bookKey}|${row.effectiveChapter}|portrait|${row.id}")
        val stored=storage.saveFromUri(row.bookKey,"portraits",fileKey(row.id)+"_user_"+UUID.randomUUID().toString().take(8),uri,768)
        val updated=visual.markAssetUser(row.id,stored.relativePath,stored.width,stored.height)
        require(updated==1)
        if(row.filePath.isNotBlank()&&row.filePath!=stored.relativePath)storage.delete(row.filePath)
        val card=database.characterCardDao.cardByInternalId(row.internalCardId)
        if(card!=null&&(card.portraitPath.isBlank()||card.portraitPath==row.filePath||card.portraitPath==storage.displayPath(row.filePath)))
            visual.setPortraitPathIfSame(card.internalId,card.portraitPath,storage.displayPath(stored.relativePath))
    }

    internal val removal = io.legado.app.data.repository.ImageRemoval(database,
        com.github.jing332.compat.fs.TtsDirProvider.baseDir(app).canonicalFile,scheduler,gate)

    private suspend fun ensureUserBase(book:String,chapter:Int,card:io.legado.app.data.entities.readaloud.RaCardEntity,
        style:RaVisualRepository.EffectiveStyle,path:String):RaVisualAssetEntity {
        val existing=visual.assetsOfBook(book).firstOrNull{it.internalCardId==card.internalId&&it.kind=="portrait_base"}
        if(existing?.source=="user"&&existing.status=="READY")return existing
        val id=existing?.id?:stable(book,card.internalId,"base")
        scheduler.cancelTask("$book|${existing?.effectiveChapter?:chapter}|portrait|$id")
        val stored=storage.saveImage(book,"portraits",fileKey(id)+"_user_"+UUID.randomUUID().toString().take(8),java.io.File(path).readBytes(),768)
        if(existing==null)visual.insertAsset(RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,chapter,"平静",style.card.id))
        require(visual.markAssetUser(id,stored.relativePath,stored.width,stored.height)==1)
        return requireNotNull(visual.asset(id))
    }
    /** Claim the exact row, not just the reusable ID. A redraw retains the last successful row and file. */
    private suspend fun submit(t: Ticket, row: RaVisualAssetEntity, priority: ImageTaskPriority,
        parent: RaVisualAssetEntity?, after: suspend () -> Unit = {}, redraw: Boolean = false,
        renderedSource: String = CardDesign.FALLBACK): Boolean {
        val task = key(row)
        if (parent != null && !models.queueRefs("synthPortrait").any { it.provider.canSendImageReferences() }) {
            if (t.manual) error("请先分配支持图生图的人物生图模型")
            return false
        }
        val bytes = parent?.let { storage.readAsReferenceJpeg(it.filePath) ?: error("参考大头照读取失败") }
        val request = ImageGenRequest(row.promptText, t.style.card.negativePrompt, "1:1", listOfNotNull(bytes),
            promptSource = renderedSource)
        // Live playback and shot anchoring may race to submit the same base. The first
        // completion itself changes portraitPath. Keep the strict lease for both attempts;
        // a stale automatic attempt must stop, not abort the caller's storyboard work.
        try { t.verify() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: IllegalStateException) { if (t.manual) throw e else return false }
        val expected = gate.withPublication(t.book,t.generation) {
            database.withTransaction {
                if (parent != null && visual.asset(parent.id) != parent) return@withTransaction null
                val prior = visual.asset(row.id)
                if (prior == null) {
                    if (!visual.insertAsset(row)) return@withTransaction null
                    row
                } else if (prior.internalCardId != t.actor || prior.bookKey != t.book ||
                    !redraw && (prior.status == "READY" || prior.source == "user")) null else prior
            }
        } ?: return false
        if (expected.status == "GENERATING" && scheduler.contains(task)) return true
        val preserve = expected.status == "READY"
        var lease = expected
        fun alive() = gate.isCurrent(t.book,t.generation)
        suspend fun matches() = alive() && visual.asset(row.id) == lease && (parent == null || visual.asset(parent.id) == parent)
        return scheduler.submit(task,t.book,t.chapter,priority,"synthPortrait",request,
            onStarted = {
                t.verify()
                check(gate.withPublication(t.book,t.generation) {
                    database.withTransaction {
                        if (!matches()) return@withTransaction false
                        if (!preserve) {
                            val started = row.copy(status = "GENERATING", failReason = "", filePath = "",
                                updatedAt = maxOf(expected.updatedAt + 1,System.currentTimeMillis()))
                            database.raVisualDao.saveAssets(listOf(started))
                            lease = started
                        }
                        true
                    }
                } == true) { "任务已失效" }
            },
            beforeRequest = { t.verify(); check(matches()) { "任务已失效" } },
            onFailure = { reason ->
                if (!preserve) database.withTransaction { if (matches()) visual.failAsset(row.id, reason) }
            },
            onComplete = { result, ref ->
                t.verify()
                check(matches()) { "任务已失效" }
                val stored = storage.saveImage(row.bookKey,"portraits",fileKey(row.id)+"_"+UUID.randomUUID(),result.bytes,768)
                var committed = false
                try {
                    committed = gate.withPublication(t.book,t.generation) {
                        t.verify()
                        database.withTransaction {
                            if (!matches()) return@withTransaction false
                            database.raVisualDao.saveAssets(listOf(row.copy(status = "READY", failReason = "", source = "ai",
                                filePath = stored.relativePath, width = stored.width, height = stored.height,
                                modelId = ref.model.modelId, updatedAt = maxOf(lease.updatedAt + 1,System.currentTimeMillis()))))
                            if (row.kind == "portrait_base") {
                                val path = storage.displayPath(stored.relativePath)
                                val old = t.snapshot.card.portraitPath
                                if (old.isBlank()) visual.setPortraitPathIfEmpty(t.actor, path)
                                else if (redraw || old == storage.displayPath(expected.filePath)) visual.setPortraitPathIfSame(t.actor, old, path)
                            }
                            true
                        }
                    } == true
                    check(committed) { "任务已失效" }
                } finally { if (!committed) storage.delete(stored.relativePath) }
                if (expected.filePath.isNotBlank() && expected.filePath != stored.relativePath &&
                    visual.assetsOfBook(t.book).none { it.filePath == expected.filePath }) storage.delete(expected.filePath)
                try { after() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: IllegalStateException) { }
            }, chapterLabel = visual.chapterLabel(row.bookKey, row.effectiveChapter))
    }
}

class StoryboardVisualService(
    private val app:Application,private val database:AppDatabase,private val visual:RaVisualRepository,
    private val storage:VisualAssetStorage,private val models:AiModelRepository,private val scheduler:ImageSynthScheduler,
    private val portraits:PortraitVisualService,private val styles:VisualStyleStore,
) {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    fun close() { scope.cancel() }
    suspend fun hasStoryboardModel() = models.queueRefs("synthStoryboard").isNotEmpty()

    /** Filter by published analysis, including manual gallery edits. Read headers only, off main. */
    fun playbackShots(book: String, source: String, chapter: Int) =
        visual.observeShots(book, source, chapter).distinctUntilChanged().map { rows ->
            withContext(Dispatchers.IO) {
                rows.map { row ->
                    val path = visual.displayImagePath(row.imagePath)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    if (row.status == "READY" && path.isNotBlank() && File(path).isFile) {
                        BitmapFactory.decodeFile(path, bounds)
                    }
                    if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                        row.copy(imagePath = path, aspect = if (bounds.outWidth > bounds.outHeight) "16:9" else "9:16")
                    } else row.copy(imagePath = "")
                }
            }
        }

    suspend fun onPlanPublished(book: String, source: String, chapter: Int, generation: Long) {
        val context = visual.chapterVisualContext(book, source, chapter)
        val config = styles.load()
        if (config.autoPortraitGenEnabled) portraits.scheduleChapter(book, chapter, context.characters, context.emotions,
            source = source, generation = generation)
        if (config.autoStoryboardGenEnabled) scheduleChapterVisuals(book, source, chapter, context.characters, context.emotions)
    }

    /** null = a real task was subscribed; an empty list = no usable portrait, do not wait.
     *  Publication commits the Room row before the scheduler marks the task finished. If a task
     *  finishes between the asset-list read and subscription, revalidate its committed snapshot. */
    internal suspend fun shotAnchors(owner: String, chapter: Int, card: RaCardEntity, doc: CardDocument?,
        style: RaVisualRepository.EffectiveStyle, assets: List<RaVisualAssetEntity>, canWait: Boolean,
        resume: suspend () -> Unit): List<RaVisualAssetEntity>? {
        val candidates = portraits.compatibleAnchors(owner, chapter, card, doc, style, assets)
        val first = candidates.firstOrNull { it.kind != "portrait_emotion" }
        if (first != null && first.status != "READY") {
            val key = "${first.bookKey}|${first.effectiveChapter}|portrait|${first.id}"
            if (canWait && scheduler.listenIfActive(key) {
                    val status = visual.asset(first.id)?.status
                    if (status == "READY" || status == "FAILED") resume()
                }) return null
            val current = visual.asset(first.id)
            if (current != first) {
                val updated = assets.filterNot { it.id == first.id } + listOfNotNull(current)
                return portraits.compatibleAnchors(owner, chapter, card, doc, style, updated).filter { it.status == "READY" }
            }
        }
        return candidates.filter { it.status == "READY" }
    }

    suspend fun scheduleChapterVisuals(book:String,source:String,chapter:Int,characterIds:List<String> = emptyList(),
        emotions:Map<String,List<String>> = emptyMap(),priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER,
        onlyShotId:String?=null,redraw:Boolean=false,awaitPortraits:Boolean=true) {
        val config = styles.load()
        val manual = priority == ImageTaskPriority.P0_MANUAL
        if (!manual && !config.autoStoryboardGenEnabled) return
        val portraitReady = config.autoPortraitGenEnabled && models.queueRefs("synthPortrait").isNotEmpty()
        val context = visual.chapterVisualContext(book, source, chapter)
        val roster = context.characters.toSet()
        val storyboardReady = models.queueRefs("synthStoryboard").isNotEmpty()
        if (!storyboardReady && !manual) return
        val shots=visual.chapterCues(book,source,chapter).shots.filter { onlyShotId==null || it.id==onlyShotId }
        val heads=database.characterCardDao.activeCards(book).associateBy{it.internalId}
        val actors = shots.associate { shot ->
            val ids = runCatching { RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson) }.getOrDefault(emptyList())
            val ordered = ids.map { context.redirects[it] ?: it }.distinct().map { id ->
                val name = visual.cardVersion(book, id, chapter)?.displayName ?: heads[id]?.displayName.orEmpty()
                id to name.takeIf { it.isNotBlank() }?.let { shot.imagePrompt.indexOf(it) }?.takeIf { it >= 0 }
            }.sortedBy { it.second ?: Int.MAX_VALUE }.map { it.first }
            shot.id to ordered
        }
        if(portraitReady&&awaitPortraits) {
            val present=shots.filter { it.modelId!="user"&&it.status!="GENERATING"&&(it.imagePath.isBlank()||redraw) }
                .flatMap { actors.getValue(it.id) }
            val available = visual.assetsOfBook(book)
            val style = visual.effectiveStyleForChapter(book, chapter, config)
            val portraitIds = mutableListOf<String>()
            for (id in present.distinct()) {
                if (id !in roster) continue
                val head = heads[id] ?: continue
                val owner = portraits.resolvePortraitOwnerCardId(book, id, chapter)
                val ownerCard = visual.atChapter(heads[owner] ?: head, chapter)
                val ownerDoc = cardsDocument(ownerCard.cardDocumentJson)
                val compatible = portraits.compatibleAnchors(owner, chapter, ownerCard, ownerDoc, style, available)
                val manualPortrait = ownerCard.userEdited && ownerCard.portraitPath.isNotBlank() &&
                    available.none { it.internalCardId == owner && it.kind == "portrait_base" && it.source != "user" }
                val failed = available.any { it.internalCardId == owner && it.kind == "portrait_base" && it.status == "FAILED" }
                if (compatible.none { it.kind != "portrait_emotion" } && !manualPortrait && !failed) portraitIds += id
            }
            if (portraitIds.isNotEmpty()) portraits.scheduleChapter(book, chapter, portraitIds, emotions,
                if (manual) ImageTaskPriority.P1_LIVE else priority, source)
        }
        if(!storyboardReady)return
        shotLoop@ for (shot in shots) {
            if((shot.imagePath.isNotBlank()&&!redraw)||shot.status=="GENERATING")continue
            if(shot.modelId=="user" || shot.status=="STALE" || shot.imagePrompt.isBlank())continue
            if(redraw) {
                scheduler.cancelTask("$book|$chapter|shot|${shot.id}")
                if(visual.updateShot(shot.id,"PLANNED",shot.imagePath,shot.modelId,"")==0)continue
            }
            val ids = actors.getValue(shot.id)
            if (ids.isEmpty()) { enqueueShot(book, chapter, shot, emptyList(), "", priority, requestedCount = 0); continue }
            val bindings = mutableListOf<String>()
            val missing = mutableListOf<String>()
            val labels = mutableListOf<String>()
            val kinds = mutableListOf<String>()
            val refBytes = mutableListOf<ByteArray>()
            val assets = visual.assetsOfBook(book)
            val currentStyle = visual.effectiveStyleForChapter(book, chapter, config)
            for (id in ids) {
                val owner = portraits.resolvePortraitOwnerCardId(book, id, chapter)
                val card = visual.atChapter(heads[owner] ?: heads[id] ?: continue, chapter)
                val name = if (id == owner) card.displayName else visual.cardVersion(book, id, chapter)?.displayName
                    ?: heads[id]?.displayName ?: card.displayName
                val doc = cardsDocument(card.cardDocumentJson)
                val canWait = portraitReady && owner in roster &&
                    (heads[id]?.roleType != "路人" || config.passerbyPortraitMode != "off")
                val snapshotAnchors = shotAnchors(owner, chapter, card, doc, currentStyle, assets, canWait) {
                    scope.launch {
                        scheduleChapterVisuals(book, source, chapter, characterIds, emotions, priority,
                            onlyShotId = shot.id, redraw = redraw, awaitPortraits = false)
                    }
                } ?: continue@shotLoop
                val bytes = snapshotAnchors.firstNotNullOfOrNull { storage.readAsReferenceJpeg(it.filePath) }
                    ?: card.portraitPath.takeIf { path -> path.isNotBlank() && card.userEdited &&
                        assets.none { it.internalCardId == owner && it.kind == "portrait_base" && it.source != "user" } }
                        ?.let { storage.readAsReferenceJpeg(it) }
                if (bytes != null) {
                    refBytes += bytes
                    val number = refBytes.size
                    val binding = "$name（${card.features(doc, "，本章特征：")}）"
                    bindings += binding
                    kinds += if (isNonHuman(card, doc)) "nonhuman" else "human"
                    labels += "参考图$number（$name）："
                } else {
                    // 角色名绑定单一主体，保留成年角色无锚点时的原始档案注记。
                    val features = card.features(doc)
                    missing += "$name（$features）"
                }
            }
            val instructions = "服饰、姿态、站位与伤势严格遵循下方画面描述，绝不张冠李戴或添加未描述的衣着。"
            enqueueShot(book, chapter, shot, refBytes, instructions, priority, labels, requestedCount = ids.size,
                bindings = bindings, kinds = kinds, unreferenced = missing)
        }
    }
    suspend fun scheduleChapterShots(book:String,source:String,chapter:Int,characterIds:List<String>,
        emotions:Map<String,List<String>>,priority:ImageTaskPriority,redraw:Boolean) =
        scheduleChapterVisuals(book,source,chapter,characterIds,emotions,priority,redraw=redraw)
    private fun cardsDocument(raw:String):CardDocument?=runCatching{RaJsonCodec.decode<CardDocument>(raw)}.getOrNull()
    private suspend fun enqueueShot(book:String,chapter:Int,shot:RaStoryboardShotEntity,refs:List<ByteArray>,extra:String,priority:ImageTaskPriority,
        labels:List<String> = emptyList(),requestedCount:Int=refs.size,bindings:List<String> = emptyList(),
        kinds:List<String> = emptyList(),unreferenced:List<String> = emptyList()) {
        val effective = visual.effectiveStyleForChapter(book, chapter, styles.load())
        val style = effective.card
        val era = effective.row?.eraNote.orEmpty()
        val prompt = listOf(extra, shot.imagePrompt, era.trim().takeIf { it.isNotBlank() }?.let { "时代背景：$it" },
            "画风要求：${style.artPrompt}", "无人为文字、界面和水印")
            .filterNotNull().filter { it.isNotBlank() }.joinToString("。")
        val key="$book|$chapter|shot|${shot.id}"
        val currentRow=visual.shot(shot.id)?:return
        if(currentRow.status=="GENERATING")return
        scheduler.submit(key,book,chapter,priority,"synthStoryboard",ImageGenRequest(prompt,style.negativePrompt,shot.aspect,refs,referenceLabels=labels,
            requestedReferenceCount=requestedCount,taskLabel="镜${shot.shotNo}·行${shot.startLine}-${shot.endLine}",
            referenceBindings=bindings,referenceKinds=kinds,unreferencedDescriptions=unreferenced),{result,ref->
            val current=visual.shot(shot.id)?:return@submit
            if(current.modelId=="user")return@submit
            val stored=storage.saveImage(book,"shots","shot_${chapter}_${shot.shotNo}_"+UUID.randomUUID().toString().take(8),result.bytes,1600)
            try {
                if(visual.updateShot(shot.id,"READY",stored.relativePath,ref.model.modelId,"")==0)storage.delete(stored.relativePath)
                else if(currentRow.imagePath.isNotBlank()&&currentRow.imagePath!=stored.relativePath)storage.delete(currentRow.imagePath)
            } catch(e:kotlinx.coroutines.CancellationException) { storage.delete(stored.relativePath);throw e }
            catch(e:Exception) { storage.delete(stored.relativePath);throw e }
        },{reason->visual.failShot(shot.id,reason)},{
            val current=visual.shot(shot.id)?:error("分镜记录已删除")
            if(current.modelId=="user")error("分镜已被用户图片替换")
            if(current.status!="GENERATING"&&!visual.claimShot(shot.id, style.id))error("分镜状态已变更")
        }, chapterLabel = visual.chapterLabel(book, chapter))
    }
    suspend fun regenerateShot(id:String,prompt:String?=null) {
        val old=visual.shot(id)?:error("分镜记录不存在");require(old.modelId!="user")
        require(old.status!="STALE" && old.imagePrompt.isNotBlank()) { "演员已变化，请先重新规划本章" }
        scheduler.cancelTask("${old.bookKey}|${old.chapterIndex}|shot|${old.id}")
        val updated=old.copy(status="PLANNED",imagePath="",failReason="",imagePrompt=prompt?.takeIf{it.isNotBlank()}?:old.imagePrompt)
        require(visual.updateShotPrompt(updated.id,updated.imagePrompt)==1) { "用户图片不可重画" }
        visual.updateShot(updated.id,"PLANNED",old.imagePath,old.modelId,"")
        val source=database.raBuildDao.allBuildsOf(old.bookKey).firstOrNull{it.chapterIndex==old.chapterIndex}?.sourceKey.orEmpty()
        val context=visual.chapterVisualContext(old.bookKey,source,old.chapterIndex)
        scheduleChapterVisuals(old.bookKey,source,old.chapterIndex,context.characters,context.emotions,ImageTaskPriority.P0_MANUAL,onlyShotId=id,redraw=true)
    }
    suspend fun replaceShotFromUri(id:String,uri:Uri) {
        val shot=visual.shot(id)?:error("分镜记录不存在")
        scheduler.cancelTask("${shot.bookKey}|${shot.chapterIndex}|shot|${shot.id}")
        val stored=storage.saveFromUri(shot.bookKey,"shots","shot_${shot.chapterIndex}_${shot.shotNo}_user_${UUID.randomUUID().toString().take(8)}",uri,1600)
        require(visual.markShotUser(id,stored.relativePath)==1)
        if(shot.imagePath.isNotBlank()&&shot.imagePath!=stored.relativePath)storage.delete(shot.imagePath)
    }
    suspend fun deleteShotFile(id:String) {
        val shot=visual.shot(id)?:return
        scheduler.cancelTask("${shot.bookKey}|${shot.chapterIndex}|shot|${shot.id}")
        if(visual.clearShotImage(id)==1&&shot.imagePath.isNotBlank())storage.delete(shot.imagePath)
    }
    suspend fun scheduleLive(book:String,source:String,chapter:Int,para:Int,cardId:String?) {
        val config = styles.load()
        if (config.autoPortraitGenEnabled && !cardId.isNullOrBlank()) {
            portraits.scheduleChapter(book, chapter, listOf(cardId), priority = ImageTaskPriority.P1_LIVE, source = source)
        }
        if (!config.autoStoryboardGenEnabled) return
        val shot=visual.chapterCues(book,source,chapter).shots.firstOrNull{para in it.startLine..it.endLine}
        if(shot!=null) {
            scheduleChapterVisuals(book,source,chapter,priority=ImageTaskPriority.P1_LIVE,onlyShotId=shot.id)
        }
    }
}
