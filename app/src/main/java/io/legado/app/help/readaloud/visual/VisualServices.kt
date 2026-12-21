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

private suspend fun RaVisualRepository.atChapter(card: RaCardEntity, chapter: Int): RaCardEntity {
    val version = cardVersion(card.bookKey, card.internalId, chapter) ?: return card
    return card.copy(displayName = version.displayName, gender = version.gender, ageBand = version.ageBand,
        roleType = version.roleType, cardDocumentJson = version.cardDocumentJson)
}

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

private fun List<CardFact>.appearanceValues(): List<String> = map { it.value.trim().replace(Regex("\\s+"), " ") }
    .filter { it.isNotBlank() && it != "无" }.distinct()

internal fun appearanceSummary(doc: CardDocument?): String = doc?.details?.appearance.orEmpty()
    .appearanceValues().sorted().joinToString("、")

private fun RaCardEntity.features(doc: CardDocument?, separator: String = "、"): String {
    if (isNonHuman(this, doc)) {
        val identities = doc?.details?.identity.orEmpty().map { it.value.trim() }
            .filter { it.isNotBlank() && it != "无" }.distinct().take(2)
        val looks = doc?.details?.appearance.orEmpty().appearanceValues()
        return (identities + broadStagePhrase(doc?.base?.age?.value ?: ageBand) + looks).joinToString(separator)
    }
    val traits = doc?.details?.appearance.orEmpty().joinToString(separator) { it.value }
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
        val identities = doc?.details?.identity.orEmpty().map { it.value.trim() }
            .filter { it.isNotBlank() && it != "无" }.distinct().take(2).joinToString("、")
        val looks = doc?.details?.appearance.orEmpty().appearanceValues().joinToString("、")
        val nature = doc?.details?.personality.orEmpty().map { it.value.trim() }
            .filter { it.isNotBlank() && it != "无" }.distinct().joinToString("、")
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
        faceSummary(doc).takeIf { it.isNotBlank() }?.let { append("，$it") }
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
        val owner = resolvePortraitOwnerCardId(book, character)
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

    /** Follow merges first, then voiceFrom, then only explicit linked earlier cards with parenthesized aliases. */
    suspend fun resolvePortraitOwnerCardId(bookKey:String,internalCardId:String):String {
        val resolved=cards.resolveInternal(bookKey,internalCardId)?:return internalCardId
        val rows=cards.allCards(bookKey);val card=rows.firstOrNull{it.internalId==resolved}?:return resolved
        val all=visual.assetsOfBook(bookKey)
        if(all.any{it.internalCardId==resolved&&it.kind=="portrait_base"&&it.source=="user"})return resolved
        if(card.userEdited&&card.portraitPath.isNotBlank()&&java.io.File(visual.displayImagePath(card.portraitPath)).isFile)return resolved
        val voice=database.characterCardDao.voice(resolved)?.voiceFromCardId
        if(!voice.isNullOrBlank()) cards.resolveInternal(bookKey,voice)?.takeIf{it!=resolved}?.let{return it}
        val doc=cards.decode(card.cardDocumentJson)
        doc?.voiceFrom?.let{voiceId->cards.resolveInternal(bookKey,voiceId)?.takeIf{owner->owner!=resolved}?.let{return it}}
        if(card.displayName.contains('(')||card.displayName.contains('（')) {
            val links=cards.linksOfCard(bookKey,resolved)
            links.flatMap{listOf(it.lowCardId,it.highCardId)}.filter{it!=resolved}
                .mapNotNull{cards.resolveInternal(bookKey,it)}.mapNotNull{id->rows.firstOrNull{it.internalId==id}}
                .filter{it.cardNumber<card.cardNumber}.minByOrNull{it.cardNumber}?.let{return it.internalId}
        }
        return resolved
    }

    /** S1/S2 发布后即落信号；无模型、未开启自动生图时同样记录，不依赖视听规划。 */
    internal suspend fun onPublished(book: String, source: String, chapter: Int, scriptReady: Boolean) {
        val config = styles.load()
        val style = visual.effectiveStyleForChapter(book, chapter, config)
        val snapshots = cards.currentVersionsAt(book, chapter)
        val nonHumanIds = ArrayList<String>()
        val specialIds = ArrayList<String>()
        val owners = database.withTransaction {
            val assets = visual.assetsOfBook(book).groupBy { it.internalCardId }
            val changed = mutableSetOf<String>()
            for (snapshot in snapshots) {
                val owner = snapshot.internalCardId
                val frozen = cards.card(owner)?.let { visual.atChapter(it, chapter) } ?: continue
                val doc = cards.decode(snapshot.cardDocumentJson)
                val nonHuman = isNonHuman(frozen, doc)
                if (nonHuman) nonHumanIds += owner
                if (frozen.roleType == "特殊") specialIds += owner
                val rows = assets[owner].orEmpty()
                val base = rows.firstOrNull { it.kind == "portrait_base" && it.appearanceVersion == 0 } ?: continue
                val previous = rows.filter { it.effectiveChapter <= chapter && it.kind == "portrait_appearance" }
                    .maxWithOrNull(compareBy<RaVisualAssetEntity> { it.effectiveChapter }.thenBy { it.appearanceVersion }) ?: base
                val next = if (nonHuman) appearanceSummary(doc) else faceSummary(doc)
                val prior = previous.changeSummary.ifBlank {
                    visual.cardVersion(book, owner, previous.effectiveChapter)?.let { version ->
                        val oldDoc = cards.decode(version.cardDocumentJson)
                        if (nonHuman) appearanceSummary(oldDoc) else faceSummary(oldDoc)
                    }.orEmpty()
                }
                if (next.isNotBlank() && next != prior) {
                    val version = rows.maxOf { it.appearanceVersion } + 1
                    val row = RaVisualAssetEntity(stable(book, owner, "appearance_v$version"), book, "portrait_appearance",
                        owner, version, chapter, styleCardId = style.card.id, changeSummary = next, referenceAssetId = base.id)
                    if (visual.insertAsset(row)) changed.add(owner)
                } else if (previous.kind == "portrait_appearance" && previous.effectiveChapter == chapter) changed.add(owner)
            }
            changed
        }
        if (!config.autoPortraitGenEnabled || models.queueRefs("synthPortrait").isEmpty()) return
        val cast = if (scriptReady) visual.chapterVisualContext(book, source, chapter) else null
        val ids = (cast?.characters.orEmpty() + owners + nonHumanIds + specialIds).distinct()
        if (ids.isNotEmpty()) scheduleChapter(book, chapter, ids, cast?.emotions.orEmpty())
    }

    suspend fun scheduleChapter(book:String,chapter:Int,characterIds:List<String>,emotionTags:Map<String,List<String>> = emptyMap(),
        priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER,afterBaseReady:suspend ()->Unit={}) {
        val config = styles.load()
        if (priority != ImageTaskPriority.P0_MANUAL && !config.autoPortraitGenEnabled) return
        if(models.queueRefs("synthPortrait").isEmpty())return
        val style=visual.effectiveStyleForChapter(book,chapter,config)
        val heads=cards.allCards(book).associateBy{it.internalId}
        for(character in characterIds.distinct()) cardLoop@{
            val original=heads[character]?:continue
            if(priority != ImageTaskPriority.P0_MANUAL && original.roleType=="路人"&&config.passerbyPortraitMode=="off")continue
            val owner=resolvePortraitOwnerCardId(book,character)
            val card=visual.atChapter(heads[owner] ?: original, chapter)
            val existing=visual.assetsOfBook(book).filter{it.internalCardId==owner&&it.status=="READY"}
            val legacyPath=card.portraitPath.takeIf { it.isNotBlank() }?.let(visual::displayImagePath)
                ?.takeIf { java.io.File(it).isFile }
            val legacyUserPath=legacyPath.takeIf { card.userEdited }
            val base=existing.anchors(owner, chapter).firstOrNull()
            val doc=cards.decode(card.cardDocumentJson)
            val buckets=emotionTags[character].orEmpty().map{EmotionBucket.classify(it).name}.distinct()
            val oneShotPasserby=card.roleType=="路人"&&config.passerbyPortraitMode=="dialogue"&&buckets.size==1
            val baseRow=base?:legacyUserPath?.let{ensureUserBase(book,chapter,card,style,it)}?:ensureBase(book,chapter,card,doc,style,priority,
                if(oneShotPasserby) buckets.singleOrNull() else null) {
                    if(!oneShotPasserby) scheduleChapter(book,chapter,listOf(character),emotionTags,priority,afterBaseReady)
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
                    scheduleChapter(book, chapter, listOf(character), emotionTags, priority, afterBaseReady)
                }
                continue
            }
            if (card.roleType == "特殊" || oneShotPasserby || card.roleType == "路人" && config.passerbyPortraitMode == "single") continue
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
                enqueue(row,ImageGenRequest(row.promptText,style.card.negativePrompt,"1:1",listOf(bytes)),priority)
            }
        }
    }

    private suspend fun ensureBase(book:String,chapter:Int,card:io.legado.app.data.entities.readaloud.RaCardEntity,doc:CardDocument?,
        style:RaVisualRepository.EffectiveStyle,priority:ImageTaskPriority,oneShotEmotion:String?=null,
        afterReady:suspend ()->Unit={}):RaVisualAssetEntity? {
        val id=stable(book,card.internalId,"base")
        val existing = visual.asset(id)
        if (existing?.status == "READY") return existing
        val prompt = headPrompt(card, doc, style, oneShotEmotion)
        val request = ImageGenRequest(prompt, style.card.negativePrompt, "1:1")
        if(existing!=null) {
            if(existing.source!="user"&&existing.status in setOf("PENDING","GENERATING","FAILED")) {
                enqueue(existing.copy(promptText=request.prompt, changeSummary=if (isNonHuman(card, doc)) appearanceSummary(doc) else faceSummary(doc), styleCardId=style.card.id),request,priority)
                scheduler.afterReady("$book|${existing.effectiveChapter}|portrait|$id",afterReady)
            }
            return null
        }
        val row=RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,card.baseChapter(chapter),oneShotEmotion?:"平静",style.card.id,
            promptText=request.prompt, changeSummary=if (isNonHuman(card, doc)) appearanceSummary(doc) else faceSummary(doc))
        if(!visual.insertAsset(row)) {
            visual.asset(id)?.let { current ->
                if(current.source!="user"&&current.status in setOf("PENDING","GENERATING","FAILED")) {
                    enqueue(current.copy(promptText=request.prompt, changeSummary=if (isNonHuman(card, doc)) appearanceSummary(doc) else faceSummary(doc), styleCardId=style.card.id),request,priority)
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
            "保持参考图中的同一主体身份，仅调整外观变化：${change.traits().joinToString("、")}。" +
                headPrompt(frozen, doc, style)
        } else "保持参考图人脸身份，仅调整面部特征：${change.traits().joinToString("、")}。" +
            headPrompt(frozen, doc, style)
    }

    suspend fun evolveAppearance(book:String,cardId:String,changeSummary:String,chapter:Int):String {
        require(changeSummary.isNotBlank())
        val owner=resolvePortraitOwnerCardId(book,cardId)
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
                if (frozen != null && isNonHuman(frozen, doc)) appearanceSummary(doc) else faceSummary(doc)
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
    private suspend fun enqueue(row:RaVisualAssetEntity,request:ImageGenRequest,priority:ImageTaskPriority,afterReady:suspend ()->Unit={}) {
        val task="${row.bookKey}|${row.effectiveChapter}|portrait|${row.id}"
        scheduler.submit(task,row.bookKey,row.effectiveChapter,priority,"synthPortrait",request,{result,ref->
            val current=visual.asset(row.id)?:return@submit
            if(current.source=="user")return@submit
            val stored=storage.saveImage(row.bookKey,"portraits",fileKey(row.id)+"_"+UUID.randomUUID().toString().take(8),result.bytes,768)
            if(visual.updateAsset(row.id,"READY",stored.relativePath,stored.width,stored.height,ref.model.modelId,"")==0) {
                storage.delete(stored.relativePath);return@submit
            }
            if(current.filePath.isNotBlank()&&current.filePath!=stored.relativePath)storage.delete(current.filePath)
            try {
                if (row.kind == "portrait_base") {
                    val path = storage.displayPath(stored.relativePath)
                    if (!visual.setPortraitPathIfEmpty(row.internalCardId, path) && current.filePath.isNotBlank()) {
                        visual.setPortraitPathIfSame(row.internalCardId, storage.displayPath(current.filePath), path)
                    }
                }
            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { }
            try { afterReady() }
            catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { }
        },{error->visual.failAsset(row.id,error)},{
            val current=visual.asset(row.id)?:error("资产记录已删除")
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
                val owner = portraits.resolvePortraitOwnerCardId(book, id)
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
                val owner = portraits.resolvePortraitOwnerCardId(book, id)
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
