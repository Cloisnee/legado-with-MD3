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

/** Portrait generation, CG references and playback share this chapter boundary. */
private fun List<RaVisualAssetEntity>.anchors(owner: String, chapter: Int) = filter {
    it.internalCardId == owner && it.status == "READY" && it.filePath.isNotBlank() &&
        ((it.kind == "portrait_base" && it.appearanceVersion == 0) ||
            (it.kind == "portrait_appearance" && it.appearanceVersion > 0 && it.effectiveChapter <= chapter))
}.sortedWith(compareByDescending<RaVisualAssetEntity> { it.kind == "portrait_appearance" }
    .thenByDescending { it.effectiveChapter <= chapter }.thenByDescending { it.effectiveChapter }
    .thenByDescending { it.appearanceVersion })

private fun RaCardEntity.baseChapter(chapter: Int) = minOf(chapter, firstChapter.coerceAtLeast(0))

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

private fun CardDocument?.identities() = this?.details?.identity.orEmpty().visualValues().take(2)

private fun RaCardEntity.visualSummary(doc: CardDocument?) =
    doc?.portraitDesign.orEmpty().ifBlank { if (isNonHuman(this, doc)) appearanceSummary(doc) else faceSummary(doc) }

private fun RaCardEntity.features(doc: CardDocument?, separator: String = "、"): String {
    if (isNonHuman(this, doc)) {
        val identities = doc.identities()
        val looks = doc?.details?.appearance.orEmpty().visualValues()
        return (identities + broadStagePhrase(doc?.base?.age?.value ?: ageBand) + looks).joinToString(separator)
    }
    val traits = doc?.details?.appearance.orEmpty().joinToString("、") { it.value }
    val profile = singleSubjectPhrase(doc?.base?.gender?.value ?: gender, doc?.base?.age?.value ?: ageBand)
    return listOf(profile, traits).filter { it.isNotBlank() }.joinToString(separator)
}

private val faceWords = setOf("眼", "目", "眸", "瞳", "眉", "额", "口", "唇", "嘴", "发", "毛", "脸", "鼻", "耳", "面", "颊", "颧", "颌", "下巴", "疤", "痣", "纹", "妆", "胡", "须", "鬓", "刘海", "寸头", "光头", "眼镜", "伤", "血")
private val nonFacial = Regex("衣|裙|裤|鞋|袍|披风|甲胄|铠甲|银甲|穿着|身穿|身披|常服|服饰|围巾|手持|手握|佩戴|背包|项链|耳环|耳坠|袖口|领口|胸口|伤口在手|门口|外套|手表|持剑|武器|头盔|发簪|发带")
private fun String.traits() = split('，', '、', '；', '。', ',', ';', '与', '及', '\n').map { it.trim() }
    .filter { it.isNotEmpty() && !nonFacial.containsMatchIn(it) }

/** 只比较外貌栏的面部片段。顺序与重复标点不触发演进。 */
internal fun faceSummary(doc: CardDocument?): String = doc?.details?.appearance.orEmpty()
    .flatMap { it.value.traits() }.filter { part -> faceWords.any { it in part } }
    .distinct().sorted().joinToString("、")

private const val HEADSHOT = "构图规范：1K 方形纯大头照，面部特写肖像，正面微侧四分之三角度，仅头部入画，脸型、五官、发型与神情清晰居中，前侧柔和漫射光照亮面部骨相与发丝，干净柔焦纯色背景，无边框无文字无多人。"

private fun headPrompt(card: RaCardEntity, doc: CardDocument?, style: RaVisualRepository.EffectiveStyle,
    emotion: String? = null): String = buildString {
    if (isNonHuman(card, doc)) {
        val cleanName = ChapterLabels.stripPasserbySuffix(card.displayName).trim()
        val identities = doc.identities().joinToString("、")
        val looks = doc?.portraitDesign.orEmpty().ifBlank { doc?.details?.appearance.orEmpty().visualValues().joinToString("、") }
        val nature = doc?.details?.personality.orEmpty().visualValues().joinToString("、")
        append("单一主体，画面仅此一个主体：$cleanName")
        if (identities.isNotEmpty()) append("（$identities）")
        append("，${broadStagePhrase(doc?.base?.age?.value ?: card.ageBand)}")
        if (looks.isNotEmpty()) append("，$looks")
        if (nature.isNotEmpty()) append("，神态气质：$nature")
        emotion?.let { append("，神态：$it") }
        style.row?.eraNote?.traits()?.firstOrNull()?.let { append("。时代背景：$it") }
        append("。画风要求：${style.card.artPrompt}")
        append("。构图规范：1K 方形主体特写，主体清晰居中展现形态、材质与神态细节，前侧柔和漫射光，干净柔焦纯色背景，无边框无文字无多余物体。")
    } else {
        append("单人主体，画面仅此一人，")
        append(singleSubjectPhrase(doc?.base?.gender?.value ?: card.gender, doc?.base?.age?.value ?: card.ageBand))
        card.visualSummary(doc).takeIf { it.isNotBlank() }?.let { append("，$it") }
        val nature = doc?.details?.personality.orEmpty().flatMap { it.value.traits() }.joinToString("、")
        if (nature.isNotEmpty()) append("，气质：$nature")
        emotion?.let { append("，表情：$it") }
        style.row?.eraNote?.traits()?.firstOrNull()?.let { append("。时代背景：$it") }
        append("。画风要求：${style.card.artPrompt.split('，').filterNot { nonFacial.containsMatchIn(it) }.joinToString("，")}。$HEADSHOT")
    }
}

class PortraitVisualService(
    private val app:Application, private val database:AppDatabase, private val cards:CharacterCardRepository,
    private val visual:RaVisualRepository, private val storage:VisualAssetStorage, private val styles:VisualStyleStore,
    private val models:AiModelRepository, private val scheduler:ImageSynthScheduler,
) {
    /** Resolve a displayable frame without scheduling generation or changing the character card. */
    suspend fun theaterPortrait(book: String, chapter: Int, character: String, bucket: EmotionBucket): String {
        val owner = resolvePortraitOwnerCardId(book, character, chapter)
        val assets = visual.assetsOfBook(book).filter { it.internalCardId == owner }
        fun readable(path: String) = path.takeIf(String::isNotBlank)?.let(visual::displayImagePath)
            ?.takeIf { File(it).isFile }
        val anchor = assets.anchors(owner, chapter).firstOrNull { readable(it.filePath) != null }
        if (anchor != null) {
            if (bucket != EmotionBucket.平静) {
                val expression = assets.firstOrNull {
                    it.kind == "portrait_emotion" && it.status == "READY" && it.effectiveChapter <= chapter &&
                        it.appearanceVersion == anchor.appearanceVersion && it.emotionBucket == bucket.name
                }
                expression?.filePath?.let(::readable)?.let { return it }
            }
            return visual.displayImagePath(anchor.filePath)
        }
        // A legacy card path must never bypass an unavailable future appearance.
        if (assets.any { it.kind == "portrait_appearance" && it.effectiveChapter > chapter }) return ""
        return database.characterCardDao.cardByInternalId(owner)?.portraitPath?.let(::readable)
            ?: visual.userPortrait(book, owner)
    }

    private fun stable(book:String,card:String,suffix:String)="va_${book}_${card}_${suffix}".replace(Regex("[^A-Za-z0-9_-]"),"_").take(230)
    private fun fileKey(id:String)=id.replace(Regex("[^A-Za-z0-9_-]"),"_").take(180)
    private fun emotionKey(bucket:String)=MessageDigest.getInstance("SHA-256").digest(bucket.toByteArray()).take(8).joinToString(""){"%02x".format(it)}

    /** 同形态继续共享本体头像；人形和非人形可以共用声音，不能共用参考图。 */
    suspend fun resolvePortraitOwnerCardId(bookKey: String, internalCardId: String, chapter: Int? = null): String {
        val resolved = cards.resolveInternal(bookKey, internalCardId) ?: return internalCardId
        val rows = cards.allCards(bookKey)
        val head = rows.firstOrNull { it.internalId == resolved } ?: return resolved
        if (visual.assetsOfBook(bookKey).any { it.internalCardId == resolved && it.kind == "portrait_base" && it.source == "user" }) return resolved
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

    /** S1/S2 发布后即落信号；无模型、未开启自动生图时同样记录，不依赖视听规划。 */
    internal suspend fun onPublished(book: String, source: String, chapter: Int, scriptReady: Boolean) {
        val config = styles.load()
        val style = visual.effectiveStyleForChapter(book, chapter, config)
        val owners = database.withTransaction {
            val assets = visual.assetsOfBook(book).groupBy { it.internalCardId }
            val scheduled = mutableSetOf<String>()
            for (snapshot in cards.currentVersionsAt(book, chapter)) {
                val owner = snapshot.internalCardId
                val frozen = cards.card(owner)?.let { visual.atChapter(it, chapter) } ?: continue
                val doc = cards.decode(frozen.cardDocumentJson)
                val nonHuman = isNonHuman(frozen, doc)
                if (nonHuman || frozen.roleType == "特殊") scheduled.add(owner)
                val rows = assets[owner].orEmpty()
                val base = rows.firstOrNull { it.kind == "portrait_base" && it.appearanceVersion == 0 } ?: continue
                val previous = rows.filter { it.effectiveChapter <= chapter && it.kind == "portrait_appearance" }
                    .maxWithOrNull(compareBy<RaVisualAssetEntity> { it.effectiveChapter }.thenBy { it.appearanceVersion }) ?: base
                val next = frozen.visualSummary(doc)
                val prior = previous.changeSummary.ifBlank {
                    visual.cardVersion(book, owner, previous.effectiveChapter)?.let { version ->
                        val oldDoc = cards.decode(version.cardDocumentJson)
                        frozen.visualSummary(oldDoc)
                    }.orEmpty()
                }
                if (next.isNotBlank() && next != prior) {
                    val version = rows.maxOf { it.appearanceVersion } + 1
                    val row = RaVisualAssetEntity(stable(book, owner, "appearance_v$version"), book, "portrait_appearance",
                        owner, version, chapter, styleCardId = style.card.id, changeSummary = next, referenceAssetId = base.id)
                    if (visual.insertAsset(row)) scheduled.add(owner)
                } else if (previous.kind == "portrait_appearance" && previous.effectiveChapter == chapter) scheduled.add(owner)
            }
            scheduled
        }
        if (!config.autoPortraitGenEnabled || models.queueRefs("synthPortrait").isEmpty()) return
        val cast = if (scriptReady) visual.chapterVisualContext(book, source, chapter) else null
        val roster = if (scriptReady) cast?.characters.orEmpty() else {
            database.chapterCardDao.atChapter(book, chapter).firstOrNull { it.sourceKey == source }
                ?.let { RaJsonCodec.decode<List<String>>(it.cardIdsJson) }.orEmpty()
        }
        val ids = (roster + owners).distinct()
        if (ids.isNotEmpty()) scheduleChapter(book, chapter, ids, cast?.emotions.orEmpty(), baseOnlyOverride = !scriptReady)
    }

    suspend fun scheduleChapter(book:String,chapter:Int,characterIds:List<String>,emotionTags:Map<String,List<String>> = emptyMap(),
        priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER, baseOnlyOverride: Boolean = false, afterBaseReady:suspend ()->Unit={}) {
        val config = styles.load()
        if (priority != ImageTaskPriority.P0_MANUAL && !config.autoPortraitGenEnabled) return
        if(models.queueRefs("synthPortrait").isEmpty())return
        val style=visual.effectiveStyleForChapter(book,chapter,config)
        val heads=cards.allCards(book).associateBy{it.internalId}
        for(character in characterIds.distinct()) cardLoop@{
            val original=heads[character]?:continue
            if(priority != ImageTaskPriority.P0_MANUAL && original.roleType=="路人"&&config.passerbyPortraitMode=="off")continue
            val owner=resolvePortraitOwnerCardId(book,character,chapter)
            val card=visual.atChapter(heads[owner] ?: original, chapter)
            val existing=visual.assetsOfBook(book).filter{it.internalCardId==owner&&it.status=="READY"}
            val legacyPath=card.portraitPath.takeIf { it.isNotBlank() }?.let(visual::displayImagePath)
                ?.takeIf { java.io.File(it).isFile }
            val legacyUserPath=legacyPath.takeIf { card.userEdited }
            val base=existing.anchors(owner, chapter).firstOrNull()
            val doc=cards.decode(card.cardDocumentJson)
            val baseOnly = baseOnlyOverride || (priority != ImageTaskPriority.P0_MANUAL && config.autoPortraitMode == "base_only")
            val buckets = if (baseOnly) emptyList() else emotionTags[character].orEmpty().map{EmotionBucket.classify(it).name}.distinct()
            val oneShotPasserby=card.roleType=="路人"&&config.passerbyPortraitMode=="dialogue"&&buckets.size==1
            val baseRow=base?:legacyUserPath?.let{ensureUserBase(book,chapter,card,style,it)}?:ensureBase(book,chapter,card,doc,style,priority,
                if(oneShotPasserby) buckets.singleOrNull() else null) {
                    if(!oneShotPasserby) scheduleChapter(book,chapter,listOf(character),emotionTags,priority,baseOnlyOverride,afterBaseReady)
                    afterBaseReady()
                }
            if(baseRow==null)continue
            val all = visual.assetsOfBook(book).filter { it.internalCardId == owner }
            val appearance = all.filter { it.kind == "portrait_appearance" && it.effectiveChapter <= chapter }
                .maxWithOrNull(compareBy<RaVisualAssetEntity> { it.effectiveChapter }.thenBy { it.appearanceVersion })
            if (appearance != null && appearance.status != "READY") {
                val taskKey = "$book|${appearance.effectiveChapter}|portrait|${appearance.id}"
                if (appearance.status != "GENERATING") {
                    val anchor = all.anchors(owner, chapter).firstOrNull { it.kind == "portrait_base" } ?: continue
                    val bytes = storage.readAsReferenceJpeg(anchor.filePath)
                    if (bytes == null) {
                        visual.updateAsset(appearance.id, "FAILED", "", 0, 0, "", "参考立绘读取失败")
                        continue
                    }
                    val updated = visual.effectiveStyleForChapter(book, appearance.effectiveChapter, config)
                    val prompt = appearancePrompt(book, owner, appearance.effectiveChapter, appearance.changeSummary, updated)
                    enqueue(appearance.copy(referenceAssetId = anchor.id, promptText = prompt, styleCardId = updated.card.id),
                        ImageGenRequest(prompt, updated.card.negativePrompt, "1:1", listOf(bytes)), priority)
                }
                if (buckets.isNotEmpty()) scheduler.afterReady(taskKey) {
                    scheduleChapter(book, chapter, listOf(character), emotionTags, priority, baseOnlyOverride, afterBaseReady)
                }
                continue
            }
            if (baseOnly) continue
            if (card.roleType == "特殊" || oneShotPasserby || card.roleType == "路人" && config.passerbyPortraitMode == "single") continue
            queueExpressions(card, doc, baseRow, chapter, style, buckets, priority)
        }
    }

    private suspend fun queueExpressions(
        card: RaCardEntity, doc: CardDocument?, baseRow: RaVisualAssetEntity, chapter: Int,
        style: RaVisualRepository.EffectiveStyle, buckets: List<String>, priority: ImageTaskPriority,
    ): Int {
        val book = card.bookKey
        val owner = card.internalId
        val existing = visual.assetsOfBook(book).filter { it.internalCardId == owner }
        var queued = 0
        for(bucket in buckets.filter{it!="平静"}) {
            if(existing.any{it.kind=="portrait_emotion"&&it.appearanceVersion==baseRow.appearanceVersion&&it.emotionBucket==bucket&&it.status=="READY"})continue
            val anchor=baseRow
            if(anchor.filePath.isBlank())continue
            val assetId=stable(book,owner,"emotion_${emotionKey(bucket)}_v${anchor.appearanceVersion}")
            val prompt = if (isNonHuman(card, doc)) {
                "保持参考图中的同一主体、品种形态与外观材质特征，只调整眼神、神态与情绪氛围：$bucket。" +
                    "构图规范：1K 方形主体特写，主体清晰居中，干净柔焦纯色背景，无边框无文字无多余物体。"
            } else "保持参考图中的同一人物、五官与发型，只调整面部表情与眼神氛围：$bucket。$HEADSHOT"
            val prior=visual.asset(assetId)
            if(prior?.source=="user")continue
            val row=if(prior==null) {
                val fresh=RaVisualAssetEntity(assetId,book,"portrait_emotion",owner,anchor.appearanceVersion,chapter,bucket,
                    style.card.id,promptText=prompt,referenceAssetId=anchor.id)
                if(!visual.insertAsset(fresh))visual.asset(assetId)?:continue else fresh
            } else prior.copy(status="PENDING",filePath="",failReason="",promptText=prompt,referenceAssetId=anchor.id)
            if(prior?.status=="GENERATING")continue
            if(prior?.status=="FAILED"&&visual.resetGeneratedAsset(assetId,prompt)!=1)continue
            val bytes=storage.readAsReferenceJpeg(anchor.filePath)
            if(bytes==null) {
                visual.updateAsset(row.id,"FAILED","",0,0,"","参考立绘读取失败")
                continue
            }
            if (enqueue(row, ImageGenRequest(row.promptText, style.card.negativePrompt, "1:1", listOf(bytes)), priority)) queued++
        }
        return queued
    }

    private suspend fun requirePortraitModel() {
        require(models.queueRefs("synthPortrait").isNotEmpty()) { "请先在「AI 模型管理 → 模型分配」配置人物立绘模型" }
    }

    /** 手动重画保留现有文件直到新图真正落盘；失败不抹掉用户上传的照片。 */
    suspend fun generateBasePortraitNow(bookKey: String, internalCardId: String): Result<String> = runCatching {
        requirePortraitModel()
        val card = requireNotNull(cards.card(internalCardId)?.takeIf { it.bookKey == bookKey }) { "人物不存在" }
        val doc = cards.decode(card.cardDocumentJson)
        val style = visual.effectiveStyleForChapter(bookKey, Int.MAX_VALUE)
        val old = visual.assetsOfBook(bookKey).firstOrNull { it.internalCardId == internalCardId && it.kind == "portrait_base" }
        val id = old?.id ?: stable(bookKey, internalCardId, "base")
        val chapter = old?.effectiveChapter ?: card.firstChapter.coerceAtLeast(0)
        scheduler.cancelTask("$bookKey|$chapter|portrait|$id")
        val row = RaVisualAssetEntity(id, bookKey, "portrait_base", internalCardId, effectiveChapter = chapter,
            styleCardId = style.card.id, changeSummary = card.visualSummary(doc), promptText = headPrompt(card, doc, style))
        val previous = database.withTransaction {
            val current = visual.asset(id)
            if (current?.status != "READY") database.raVisualDao.saveAssets(listOf(row))
            current?.takeIf { it.status == "READY" }
        }
        check(enqueue(row, ImageGenRequest(row.promptText, style.card.negativePrompt, "1:1"),
            ImageTaskPriority.P0_MANUAL, replaceBase = previous, replacePath = card.portraitPath)) { "未能提交大头照任务" }
        id
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    suspend fun generateEmotionPortraitsNow(bookKey: String, internalCardId: String): Result<Int> = runCatching {
        requirePortraitModel()
        val card = requireNotNull(cards.card(internalCardId)?.takeIf { it.bookKey == bookKey }) { "人物不存在" }
        val style = visual.effectiveStyleForChapter(bookKey, Int.MAX_VALUE)
        val row = visual.assetsOfBook(bookKey).firstOrNull {
            it.internalCardId == internalCardId && it.kind == "portrait_base" && it.status == "READY"
        } ?: card.portraitPath.takeIf { it.isNotBlank() && File(visual.displayImagePath(it)).isFile }
            ?.let { ensureUserBase(bookKey, card.firstChapter, card, style, visual.displayImagePath(it)) }
        val base = requireNotNull(row?.takeIf { it.filePath.isNotEmpty() && File(storage.displayPath(it.filePath)).isFile }) {
            "请先生成或上传基准大头照"
        }
        val buckets = database.raVisualDao.speakingEmotions(bookKey, internalCardId).map { EmotionBucket.classify(it).name }
            .distinct().filterNot { it == "平静" }.ifEmpty { listOf("开心", "愤怒", "难过", "惊讶") }
        queueExpressions(card, cards.decode(card.cardDocumentJson), base, base.effectiveChapter,
            style, buckets, ImageTaskPriority.P0_MANUAL)
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }

    private suspend fun ensureBase(book:String,chapter:Int,card:io.legado.app.data.entities.readaloud.RaCardEntity,doc:CardDocument?,
        style:RaVisualRepository.EffectiveStyle,priority:ImageTaskPriority,oneShotEmotion:String?=null,
        afterReady:suspend ()->Unit={}):RaVisualAssetEntity? {
        val id=stable(book,card.internalId,"base")
        val existing = visual.asset(id)
        if (existing?.status == "READY") return existing
        val summary = card.visualSummary(doc)
        val prompt = headPrompt(card, doc, style, oneShotEmotion)
        val request = ImageGenRequest(prompt, style.card.negativePrompt, "1:1")
        if(existing!=null) {
            if(existing.source!="user"&&existing.status in setOf("PENDING","GENERATING","FAILED")) {
                enqueue(existing.copy(promptText=request.prompt, changeSummary=summary, styleCardId=style.card.id),request,priority)
                scheduler.afterReady("$book|${existing.effectiveChapter}|portrait|$id",afterReady)
            }
            return null
        }
        val row=RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,card.baseChapter(chapter),oneShotEmotion?:"平静",style.card.id,
            promptText=request.prompt, changeSummary=summary)
        if(!visual.insertAsset(row)) {
            visual.asset(id)?.let { current ->
                if(current.source!="user"&&current.status in setOf("PENDING","GENERATING","FAILED")) {
                    enqueue(current.copy(promptText=request.prompt, changeSummary=summary, styleCardId=style.card.id),request,priority)
                    scheduler.afterReady("$book|${current.effectiveChapter}|portrait|$id",afterReady)
                }
            }
            return null
        }
        enqueue(row,request,priority,afterReady)
        return null
    }

    private suspend fun appearancePrompt(book: String, owner: String, chapter: Int, change: String,
        style: RaVisualRepository.EffectiveStyle): String {
        val card = requireNotNull(cards.card(owner)?.takeIf { it.bookKey == book })
        val frozen = visual.atChapter(card, chapter)
        val doc = cards.decode(frozen.cardDocumentJson)
        return if (isNonHuman(frozen, doc)) {
            "保持参考图中的同一主体身份，仅调整外观变化：${change.trim()}。" +
                headPrompt(frozen, doc, style)
        } else "保持参考图人脸身份，仅调整面部特征：${change.traits().joinToString("、")}。" +
            headPrompt(frozen, doc, style)
    }

    suspend fun evolveAppearance(book:String,cardId:String,changeSummary:String,chapter:Int):String {
        require(changeSummary.isNotBlank())
        val owner=resolvePortraitOwnerCardId(book,cardId,chapter)
        val style = visual.effectiveStyleForChapter(book, chapter)
        val anchor = visual.assetsOfBook(book).anchors(owner, chapter).firstOrNull { it.kind == "portrait_base" } ?: error("人物基准图尚未就绪")
        val version=(visual.assetsOfBook(book).filter{it.internalCardId==owner&&it.kind=="portrait_appearance"}.maxOfOrNull{it.appearanceVersion}?:0)+1
        val row=RaVisualAssetEntity(stable(book,owner,"appearance_v$version"),book,"portrait_appearance",owner,version,chapter,
            styleCardId=style.card.id,changeSummary=changeSummary,
            promptText=appearancePrompt(book, owner, chapter, changeSummary, style),referenceAssetId=anchor.id)
        require(visual.insertAsset(row)) { "该外观版本已存在" }
        val bytes=storage.readAsReferenceJpeg(anchor.filePath)
        if(bytes==null) {
            visual.updateAsset(row.id,"FAILED","",0,0,"","基准图读取失败")
            error("基准图读取失败")
        }
        enqueue(row,ImageGenRequest(row.promptText,style.card.negativePrompt,referenceImages=listOf(bytes)),ImageTaskPriority.P0_MANUAL)
        return row.id
    }

    suspend fun regenerateAsset(id:String,prompt:String?=null) {
        val old=visual.asset(id)?:error("立绘记录不存在");require(old.source!="user")
        scheduler.cancelTask("${old.bookKey}|${old.effectiveChapter}|portrait|${old.id}")
        val style = visual.effectiveStyleForChapter(old.bookKey, old.effectiveChapter)
        val frozen = cards.card(old.internalCardId)?.let { visual.atChapter(it, old.effectiveChapter) }
        val doc = frozen?.let { cards.decode(it.cardDocumentJson) }
        val nextPrompt = prompt?.takeIf { it.isNotBlank() && it != old.promptText } ?: when (old.kind) {
            "portrait_base" -> headPrompt(requireNotNull(frozen), doc, style, old.emotionBucket.takeUnless { it == "平静" })
            "portrait_appearance" -> appearancePrompt(old.bookKey, old.internalCardId, old.effectiveChapter, old.changeSummary, style)
            else -> old.promptText
        }
        val ref = if (old.kind == "portrait_base") null else {
            visual.assetsOfBook(old.bookKey).anchors(old.internalCardId, old.effectiveChapter).firstOrNull { anchor ->
                when (old.kind) {
                    "portrait_emotion" -> anchor.appearanceVersion == old.appearanceVersion
                    "portrait_appearance" -> anchor.kind == "portrait_base"
                    else -> false
                }
            }
        }
        val row = old.copy(status = "PENDING", promptText = nextPrompt, failReason = "", referenceAssetId = ref?.id,
            styleCardId = style.card.id, changeSummary = if (old.kind == "portrait_base") {
                frozen?.visualSummary(doc) ?: old.changeSummary
            } else old.changeSummary)
        val bytes=ref?.filePath?.let{storage.readAsReferenceJpeg(it)}
        require(old.kind == "portrait_base" || bytes != null) { "参考大头照尚未就绪" }
        require(visual.resetGeneratedAsset(id,nextPrompt)==1) { "用户图片不可重画" }
        enqueue(row,ImageGenRequest(row.promptText,style.card.negativePrompt,referenceImages=listOfNotNull(bytes)),ImageTaskPriority.P0_MANUAL)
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

    suspend fun deleteAssetFile(id:String) {
        val row=visual.asset(id)?:return
        scheduler.cancelTask("${row.bookKey}|${row.effectiveChapter}|portrait|${row.id}")
        if(row.source=="user")visual.removeAsset(id)?:return
        else visual.updateAsset(id,"PENDING","",0,0,"","")
        if(row.filePath.isNotBlank())storage.delete(row.filePath)
        if(row.kind=="portrait_base")
            visual.clearPortraitPathIfSame(row.internalCardId,row.filePath)
    }

    private suspend fun ensureUserBase(book:String,chapter:Int,card:io.legado.app.data.entities.readaloud.RaCardEntity,
        style:RaVisualRepository.EffectiveStyle,path:String):RaVisualAssetEntity {
        val existing=visual.assetsOfBook(book).firstOrNull{it.internalCardId==card.internalId&&it.kind=="portrait_base"}
        if(existing?.source=="user"&&existing.status=="READY")return existing
        val id=existing?.id?:stable(book,card.internalId,"base")
        scheduler.cancelTask("$book|${existing?.effectiveChapter?:chapter}|portrait|$id")
        val stored=storage.saveImage(book,"portraits",fileKey(id)+"_user_"+UUID.randomUUID().toString().take(8),java.io.File(path).readBytes(),768)
        if(existing==null)visual.insertAsset(RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,card.baseChapter(chapter),"平静",style.card.id))
        require(visual.markAssetUser(id,stored.relativePath,stored.width,stored.height)==1)
        return requireNotNull(visual.asset(id))
    }
    private suspend fun enqueue(row:RaVisualAssetEntity,request:ImageGenRequest,priority:ImageTaskPriority,afterReady:suspend ()->Unit={},
        replaceBase: RaVisualAssetEntity? = null, replacePath: String? = null): Boolean {
        val task="${row.bookKey}|${row.effectiveChapter}|portrait|${row.id}"
        return scheduler.submit(task,row.bookKey,row.effectiveChapter,priority,"synthPortrait",request,{result,ref->
            val current=visual.asset(row.id)?:return@submit
            if (replaceBase != null && current != replaceBase || replaceBase == null && current.source == "user") return@submit
            val stored=storage.saveImage(row.bookKey,"portraits",fileKey(row.id)+"_"+UUID.randomUUID().toString().take(8),result.bytes,768)
            val committed = try {
                database.withTransaction {
                    if (replaceBase != null) {
                        if (visual.asset(row.id) != replaceBase) return@withTransaction false
                        database.raVisualDao.saveAssets(listOf(row))
                    }
                    if (visual.updateAsset(row.id,"READY",stored.relativePath,stored.width,stored.height,ref.model.modelId,"")==0)
                        return@withTransaction false
                    if (row.kind == "portrait_base") {
                        val path = storage.displayPath(stored.relativePath)
                        if (replacePath != null) visual.setPortraitPathIfSame(row.internalCardId, replacePath, path)
                        else if (!visual.setPortraitPathIfEmpty(row.internalCardId, path) && current.filePath.isNotBlank()) {
                            visual.setPortraitPathIfSame(row.internalCardId, storage.displayPath(current.filePath), path)
                        }
                    }
                    true
                }
            } catch (e: Exception) { storage.delete(stored.relativePath); throw e }
            if (!committed) { storage.delete(stored.relativePath); return@submit }
            if(current.filePath.isNotBlank()&&current.filePath!=stored.relativePath)storage.delete(current.filePath)
            try { afterReady() }
            catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { }
        },{error->visual.failAsset(row.id,error)},{
            val current=visual.asset(row.id)?:error("资产记录已删除")
            if (replaceBase != null) {
                check(current == replaceBase) { "资产已更新" }
                return@submit
            }
            if(current.source=="user")error("资产已被用户图片替换")
            if(current.status!="GENERATING"&&!visual.claimAsset(row))error("资产状态已变更")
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

    suspend fun scheduleChapterVisuals(book:String,source:String,chapter:Int,characterIds:List<String> = emptyList(),
        emotions:Map<String,List<String>> = emptyMap(),priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER,
        onlyShotId:String?=null,redraw:Boolean=false,awaitPortraits:Boolean=true) {
        val config = styles.load()
        val manual = priority == ImageTaskPriority.P0_MANUAL
        if (!manual && !config.autoStoryboardGenEnabled) return
        val portraitReady = (manual || config.autoPortraitGenEnabled) && models.queueRefs("synthPortrait").isNotEmpty()
        val storyboardReady = models.queueRefs("synthStoryboard").isNotEmpty()
        if (!storyboardReady && !manual) return
        val shots=visual.chapterCues(book,source,chapter).shots.filter { onlyShotId==null || it.id==onlyShotId }
        val heads=database.characterCardDao.activeCards(book).associateBy{it.internalId}
        val actors = shots.associate { shot ->
            val ids = runCatching { RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson) }.getOrDefault(emptyList())
            val ordered = ids.distinct().map { id ->
                val name = visual.cardVersion(book, id, chapter)?.displayName ?: heads[id]?.displayName.orEmpty()
                id to name.takeIf { it.isNotBlank() }?.let { shot.imagePrompt.indexOf(it) }?.takeIf { it >= 0 }
            }.sortedBy { it.second ?: Int.MAX_VALUE }.take(2).map { it.first }
            shot.id to ordered
        }
        if(portraitReady&&awaitPortraits) {
            val present=shots.filter { it.modelId!="user"&&it.status!="GENERATING"&&(it.imagePath.isBlank()||redraw) }
                .flatMap { actors.getValue(it.id) }
            val available = visual.assetsOfBook(book)
            val bases = available.filter { it.kind == "portrait_base" }.associateBy { it.internalCardId }
            // Only a manual whole-chapter request also owns the dialogue cast. Automatic shots
            // consume ready references directly and can only ask for missing on-screen anchors.
            val requested = if (manual && onlyShotId == null) characterIds + present else present
            val portraitIds = requested.distinct().filter { id ->
                val owner = portraits.resolvePortraitOwnerCardId(book, id, chapter)
                manual || (bases[owner]?.status != "FAILED" && (available.anchors(owner, chapter).isEmpty() ||
                    available.any { it.internalCardId == owner && it.kind == "portrait_appearance" &&
                        it.effectiveChapter <= chapter && it.status == "PENDING" }))
            }
            if (portraitIds.isNotEmpty()) portraits.scheduleChapter(book, chapter, portraitIds, emotions, priority)
        }
        if(!storyboardReady)return
        for(shot in shots) {
            if((shot.imagePath.isNotBlank()&&!redraw)||shot.status=="GENERATING")continue
            if(shot.modelId=="user")continue
            if(redraw) {
                scheduler.cancelTask("$book|$chapter|shot|${shot.id}")
                if(visual.updateShot(shot.id,"PLANNED",shot.imagePath,shot.modelId,"")==0)continue
            }
            val ids = actors.getValue(shot.id)
            if (ids.isEmpty()) { enqueueShot(book, chapter, shot, emptyList(), "", priority); continue }
            val bindings = mutableListOf<String>()
            val missing = mutableListOf<String>()
            val labels = mutableListOf<String>()
            val refBytes = mutableListOf<ByteArray>()
            var hasNonHumanReference = false
            var hasHumanReference = false
            val waiting = mutableListOf<RaVisualAssetEntity>()
            val assets = visual.assetsOfBook(book)
            for (id in ids) {
                val owner = portraits.resolvePortraitOwnerCardId(book, id, chapter)
                val card = visual.atChapter(heads[owner] ?: heads[id] ?: continue, chapter)
                val name = if (id == owner) card.displayName else visual.cardVersion(book, id, chapter)?.displayName
                    ?: heads[id]?.displayName ?: card.displayName
                val doc = cardsDocument(card.cardDocumentJson)
                val row = assets.firstOrNull { it.internalCardId == owner && it.kind == "portrait_base" }
                val pending = assets.filter { it.internalCardId == owner && it.kind == "portrait_appearance" && it.effectiveChapter <= chapter }
                    .maxWithOrNull(compareBy<RaVisualAssetEntity> { it.effectiveChapter }.thenBy { it.appearanceVersion })
                if (portraitReady && row?.status == "READY" && pending?.status in setOf("PENDING", "GENERATING") &&
                    !(!manual && heads[id]?.roleType == "路人" && config.passerbyPortraitMode == "off")) {
                    waiting += requireNotNull(pending)
                    continue
                }
                val bytes = assets.anchors(owner, chapter).firstNotNullOfOrNull { storage.readAsReferenceJpeg(it.filePath) }
                    ?: card.portraitPath.takeIf { it.isNotBlank() && (row == null || row.effectiveChapter <= chapter) }?.let { storage.readAsReferenceJpeg(it) }
                if (bytes != null) {
                    refBytes += bytes
                    if (isNonHuman(card, doc)) hasNonHumanReference = true else hasHumanReference = true
                    val number = refBytes.size
                    bindings += "参考图$number = $name（${card.features(doc, "，本章特征：")}）"
                    labels += "参考图$number（$name）："
                } else if (portraitReady && row?.status in setOf("PENDING", "GENERATING") &&
                    !(!manual && heads[id]?.roleType == "路人" && config.passerbyPortraitMode == "off")) {
                    waiting += requireNotNull(row)
                } else {
                    // 角色名绑定单一主体，保留成年角色无锚点时的原始档案注记。
                    val features = card.features(doc)
                    missing += "$name：$features"
                }
            }
            if(waiting.isNotEmpty()) {
                // Wait for one real dependency at a time; both success and failure re-evaluate the remaining anchors.
                val dependency=waiting.first()
                scheduler.afterFinished("$book|${dependency.effectiveChapter}|portrait|${dependency.id}") {
                    val status=visual.asset(dependency.id)?.status
                    if(status=="READY"||status=="FAILED")scope.launch {
                        scheduleChapterVisuals(book,source,chapter,characterIds,emotions,priority,onlyShotId=shot.id,redraw=redraw,awaitPortraits=false)
                    }
                }
                continue
            }
            val instructions = buildString {
                if (bindings.isNotEmpty()) {
                    append("【参考图绑定】${bindings.joinToString("；")}。")
                    if (hasNonHumanReference) append("主体形态与外观材质严格保持对应参考图一致。")
                    if (hasHumanReference) append("人物五官、脸型与发色严格保持对应参考图一致。")
                }
                if (missing.isNotEmpty()) append("无参考图角色：${missing.joinToString("；")}。")
                append("服饰、姿态、站位与伤势严格遵循下方画面描述，绝不张冠李戴或添加未描述的衣着。")
            }
            enqueueShot(book, chapter, shot, refBytes, instructions, priority, labels)
        }
    }
    suspend fun scheduleChapterShots(book:String,source:String,chapter:Int,characterIds:List<String>,
        emotions:Map<String,List<String>>,priority:ImageTaskPriority,redraw:Boolean) =
        scheduleChapterVisuals(book,source,chapter,characterIds,emotions,priority,redraw=redraw)
    private fun cardsDocument(raw:String):CardDocument?=runCatching{RaJsonCodec.decode<CardDocument>(raw)}.getOrNull()
    private suspend fun enqueueShot(book:String,chapter:Int,shot:RaStoryboardShotEntity,refs:List<ByteArray>,extra:String,priority:ImageTaskPriority,labels:List<String> = emptyList()) {
        val effective = visual.effectiveStyleForChapter(book, chapter, styles.load())
        val style = effective.card
        val era = effective.row?.eraNote.orEmpty()
        val prompt = listOf(extra, shot.imagePrompt, era.trim().takeIf { it.isNotBlank() }?.let { "时代背景：$it" },
            "画风要求：${style.artPrompt}", "无人为文字、界面和水印")
            .filterNotNull().filter { it.isNotBlank() }.joinToString("。")
        val key="$book|$chapter|shot|${shot.id}"
        val currentRow=visual.shot(shot.id)?:return
        if(currentRow.status=="GENERATING")return
        scheduler.submit(key,book,chapter,priority,"synthStoryboard",ImageGenRequest(prompt,style.negativePrompt,shot.aspect,refs,referenceLabels=labels),{result,ref->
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
            portraits.scheduleChapter(book, chapter, listOf(cardId), priority = ImageTaskPriority.P1_LIVE)
        }
        if (!config.autoStoryboardGenEnabled) return
        val shot=visual.chapterCues(book,source,chapter).shots.firstOrNull{para in it.startLine..it.endLine}
        if(shot!=null) {
            scheduleChapterVisuals(book,source,chapter,priority=ImageTaskPriority.P1_LIVE,onlyShotId=shot.id)
        }
    }
}
