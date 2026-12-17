package io.legado.app.help.readaloud.visual

import android.app.Application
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
        (it.kind == "portrait_base" || it.kind == "portrait_appearance" && it.effectiveChapter <= chapter)
}.sortedByDescending { it.appearanceVersion }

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

private fun RaCardEntity.features(doc: CardDocument?, separator: String = "、"): String {
    val traits = doc?.details?.appearance.orEmpty().joinToString("、") { it.value }
    val profile = singleSubjectPhrase(doc?.base?.gender?.value ?: gender, doc?.base?.age?.value ?: ageBand)
    return listOf(profile, traits).filter { it.isNotBlank() }.joinToString(separator)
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

    suspend fun scheduleChapter(book:String,chapter:Int,characterIds:List<String>,emotionTags:Map<String,List<String>> = emptyMap(),
        priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER,afterBaseReady:suspend ()->Unit={}) {
        if(models.queueRefs("synthPortrait").isEmpty())return
        val config=styles.load();val style=visual.effectiveStyleForChapter(book,chapter,config)
        val heads=cards.allCards(book).associateBy{it.internalId}
        for(character in characterIds.distinct()) cardLoop@{
            val original=heads[character]?:continue
            if(original.roleType=="路人"&&config.passerbyPortraitMode=="off")continue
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
            if(oneShotPasserby||card.roleType=="路人"&&config.passerbyPortraitMode=="single")continue
            val appearanceRows=visual.assetsOfBook(book).filter{it.internalCardId==owner&&it.kind=="portrait_appearance"&&it.effectiveChapter<=chapter&&it.status in setOf("PENDING","FAILED")}
            for(appearance in appearanceRows) {
                val anchor = visual.assetsOfBook(book).anchors(owner, appearance.effectiveChapter)
                    .firstOrNull { it.appearanceVersion < appearance.appearanceVersion } ?: continue
                val bytes=storage.readAsReferenceJpeg(anchor.filePath)
                if(bytes==null) {
                    visual.updateAsset(appearance.id,"FAILED","",0,0,"","参考立绘读取失败")
                    continue
                }
                val prompt = appearancePrompt(book, owner, appearance.effectiveChapter,
                    appearance.changeSummary.ifBlank { appearance.promptText })
                enqueue(appearance.copy(referenceAssetId=anchor.id,promptText=prompt),ImageGenRequest(prompt,style.card.negativePrompt,"1:1",listOf(bytes)),priority)
            }
            for(bucket in buckets.filter{it!="平静"}) {
                if(existing.any{it.kind=="portrait_emotion"&&it.appearanceVersion==baseRow.appearanceVersion&&it.emotionBucket==bucket&&it.status=="READY"})continue
                val anchor=baseRow
                if(anchor.filePath.isBlank())continue
                val assetId=stable(book,owner,"emotion_${emotionKey(bucket)}_v${anchor.appearanceVersion}")
                val prompt="保持参考图中的同一人物、发型和服饰，只调整面部表情与眼神氛围：$bucket"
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
        visual.asset(id)?.takeIf{it.status=="READY"}?.let{return it}
        val desc = listOfNotNull("单人头肩肖像，画面仅此一人", card.features(doc),
            doc?.details?.identity.orEmpty().joinToString("、") { it.value },
            doc?.details?.personality.orEmpty().joinToString("、") { it.value },
            oneShotEmotion?.let { "表情：$it" }).filter { it.isNotBlank() }.joinToString("，")
        val prompt = buildString {
            append(desc)
            style.row?.eraNote?.takeIf(String::isNotBlank)?.let { append("。时代服饰语境：$it") }
            append("。画风要求：${style.card.artPrompt}")
            append("。构图规范：1K 方形肩部与锁骨以上的头肩特写肖像，正面微侧四分之三角度，")
            append("清晰饱满五官居中，前侧柔和漫射光照亮面部骨相与发丝，干净柔焦纯色背景，无边框无文字无多人。")
        }
        val request = ImageGenRequest(prompt, style.card.negativePrompt, "1:1")
        val existing=visual.asset(id)
        if(existing!=null) {
            if(existing.source!="user"&&existing.status in setOf("PENDING","GENERATING","FAILED")) {
                enqueue(existing.copy(promptText=request.prompt),request,priority)
                scheduler.afterReady("$book|${existing.effectiveChapter}|portrait|$id",afterReady)
            }
            return null
        }
        val row=RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,chapter,oneShotEmotion?:"平静",style.card.id,
            promptText=request.prompt)
        if(!visual.insertAsset(row)) {
            visual.asset(id)?.let { current ->
                if(current.source!="user"&&current.status in setOf("PENDING","GENERATING","FAILED")) {
                    enqueue(current.copy(promptText=request.prompt),request,priority)
                    scheduler.afterReady("$book|${current.effectiveChapter}|portrait|$id",afterReady)
                }
            }
            return null
        }
        enqueue(row,request,priority,afterReady)
        return null
    }

    private suspend fun appearancePrompt(book: String, owner: String, chapter: Int, change: String): String {
        val card = cards.card(owner)?.takeIf { it.bookKey == book }?.let { visual.atChapter(it, chapter) }
        val traits = card?.features(cards.decode(card.cardDocumentJson)).orEmpty()
        return "严格保持参考图中的人物五官、发型基调和画风，本章特征：$traits。只按变化说明调整服装与造型：$change"
    }

    suspend fun evolveAppearance(book:String,cardId:String,changeSummary:String,chapter:Int):String {
        require(changeSummary.isNotBlank())
        val owner=resolvePortraitOwnerCardId(book,cardId)
        val anchor = visual.assetsOfBook(book).anchors(owner, chapter).firstOrNull() ?: error("人物基准图尚未就绪")
        val version=(visual.assetsOfBook(book).filter{it.internalCardId==owner&&it.kind=="portrait_appearance"}.maxOfOrNull{it.appearanceVersion}?:0)+1
        val row=RaVisualAssetEntity(stable(book,owner,"appearance_v$version"),book,"portrait_appearance",owner,version,chapter,
            styleCardId=anchor.styleCardId,changeSummary=changeSummary,
            promptText=appearancePrompt(book, owner, chapter, changeSummary),referenceAssetId=anchor.id)
        require(visual.insertAsset(row)) { "该外观版本已存在" }
        val bytes=storage.readAsReferenceJpeg(anchor.filePath)
        if(bytes==null) {
            visual.updateAsset(row.id,"FAILED","",0,0,"","基准图读取失败")
            error("基准图读取失败")
        }
        enqueue(row,ImageGenRequest(row.promptText,referenceImages=listOf(bytes)),ImageTaskPriority.P0_MANUAL)
        return row.id
    }

    suspend fun regenerateAsset(id:String,prompt:String?=null) {
        val old=visual.asset(id)?:error("立绘记录不存在");require(old.source!="user")
        scheduler.cancelTask("${old.bookKey}|${old.effectiveChapter}|portrait|${old.id}")
        val nextPrompt=prompt?.takeIf{it.isNotBlank()}?:old.promptText
        require(visual.resetGeneratedAsset(id,nextPrompt)==1) { "用户图片不可重画" }
        val ref = if (old.kind == "portrait_base") null else {
            visual.assetsOfBook(old.bookKey).anchors(old.internalCardId, old.effectiveChapter).firstOrNull { anchor ->
                when (old.kind) {
                    "portrait_emotion" -> anchor.appearanceVersion == old.appearanceVersion
                    "portrait_appearance" -> anchor.appearanceVersion < old.appearanceVersion
                    else -> false
                }
            }
        }
        val row=old.copy(status="PENDING",promptText=nextPrompt,failReason="",referenceAssetId=ref?.id)
        val bytes=ref?.filePath?.let{storage.readAsReferenceJpeg(it)}
        enqueue(row,ImageGenRequest(row.promptText,referenceImages=listOfNotNull(bytes)),ImageTaskPriority.P0_MANUAL)
    }

    suspend fun replacePortraitFromUri(book:String,chapter:Int,cardId:String,uri:Uri) {
        val card=cards.card(cardId)?:error("人物记录不存在")
        require(card.bookKey==book)
        val base=visual.assetsOfBook(book).firstOrNull{it.internalCardId==cardId&&it.kind=="portrait_base"}
        val id=base?.id?:stable(book,cardId,"base")
        if(base==null) {
            val style=visual.effectiveStyleForChapter(book,chapter)
            visual.insertAsset(RaVisualAssetEntity(id,book,"portrait_base",cardId,effectiveChapter=chapter,styleCardId=style.card.id))
        }
        replaceAssetFromUri(id,uri)
        visual.asset(id)?.let{visual.setPortraitPath(cardId,storage.displayPath(it.filePath))}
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
        if(existing==null)visual.insertAsset(RaVisualAssetEntity(id,book,"portrait_base",card.internalId,0,chapter,"平静",style.card.id))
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
                if(row.kind=="portrait_base")visual.setPortraitPathIfEmpty(row.internalCardId,storage.displayPath(stored.relativePath))
            } catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { }
            try { afterReady() }
            catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { }
        },{error->visual.failAsset(row.id,error)},{
            val current=visual.asset(row.id)?:error("资产记录已删除")
            if(current.source=="user")error("资产已被用户图片替换")
            if(current.status!="GENERATING"&&!visual.claimAsset(row.id, row.promptText, row.referenceAssetId))error("资产状态已变更")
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

    suspend fun scheduleChapterVisuals(book:String,source:String,chapter:Int,characterIds:List<String>,
        emotions:Map<String,List<String>> = emptyMap(),priority:ImageTaskPriority=ImageTaskPriority.P2_CHAPTER,
        onlyShotId:String?=null,redraw:Boolean=false,awaitPortraits:Boolean=true) {
        val portraitReady=models.queueRefs("synthPortrait").isNotEmpty()
        val storyboardReady=models.queueRefs("synthStoryboard").isNotEmpty()
        if(!portraitReady&&!storyboardReady)return
        val shots=visual.chapterCues(book,source,chapter).shots.filter { onlyShotId==null || it.id==onlyShotId }
        val config=styles.load()
        val heads=database.characterCardDao.activeCards(book).associateBy{it.internalId}
        if(portraitReady&&awaitPortraits) {
            val present=shots.filter { it.shotType=="cg"&&it.modelId!="user"&&it.status!="GENERATING"&&(it.imagePath.isBlank()||redraw) }
                .flatMap { runCatching{RaJsonCodec.decode<List<String>>(it.presentCardIdsJson)}.getOrDefault(emptyList()).take(2) }
            val bases=visual.assetsOfBook(book).filter{it.kind=="portrait_base"}.associateBy{it.internalCardId}
            // A failed base is a terminal dependency, not an automatic retry loop. Manual portrait generation can retry it.
            val portraitIds=(characterIds+present).distinct().filter {
                bases[portraits.resolvePortraitOwnerCardId(book,it)]?.status!="FAILED"
            }
            portraits.scheduleChapter(book,chapter,portraitIds,emotions,priority)
        }
        if(!storyboardReady)return
        for(shot in shots) {
            if((shot.imagePath.isNotBlank()&&!redraw)||shot.status=="GENERATING")continue
            if(shot.modelId=="user")continue
            if(redraw) {
                scheduler.cancelTask("$book|$chapter|shot|${shot.id}")
                if(visual.updateShot(shot.id,"PLANNED",shot.imagePath,shot.modelId,"")==0)continue
            }
            if(shot.shotType=="scene") { enqueueShot(book,chapter,shot,emptyList(),"",priority);continue }
            val ids=runCatching{RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson)}.getOrDefault(emptyList()).take(2)
            val bindings = mutableListOf<String>()
            val missing = mutableListOf<String>()
            val labels = mutableListOf<String>()
            val refBytes = mutableListOf<ByteArray>()
            val waiting = mutableListOf<RaVisualAssetEntity>()
            val assets = visual.assetsOfBook(book)
            for (id in ids) {
                val owner = portraits.resolvePortraitOwnerCardId(book, id)
                val card = visual.atChapter(heads[owner] ?: heads[id] ?: continue, chapter)
                val name = if (id == owner) card.displayName else visual.cardVersion(book, id, chapter)?.displayName
                    ?: heads[id]?.displayName ?: card.displayName
                val doc = cardsDocument(card.cardDocumentJson)
                val row = assets.firstOrNull { it.internalCardId == owner && it.kind == "portrait_base" }
                val bytes = assets.anchors(owner, chapter).firstNotNullOfOrNull { storage.readAsReferenceJpeg(it.filePath) }
                    ?: card.portraitPath.takeIf { it.isNotBlank() }?.let { storage.readAsReferenceJpeg(it) }
                if (bytes != null) {
                    refBytes += bytes
                    val number = refBytes.size
                    bindings += "参考图$number = $name（${card.features(doc, "，本章特征：")}）"
                    labels += "参考图$number（$name）："
                } else if (portraitReady && row?.status in setOf("PENDING", "GENERATING") &&
                    !(heads[id]?.roleType == "路人" && config.passerbyPortraitMode == "off")) {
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
                    append("【参考图绑定】${bindings.joinToString("；")}。人物五官、脸型与发色严格保持对应参考图一致。")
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
        val config=styles.load();val style=config.cards.firstOrNull{it.id==shot.styleCardId}?:VisualStyleStore.defaults.first()
        val effective=visual.effectiveStyleForChapter(book,chapter)
        val era=effective.row?.let{"${it.eraNote} ${it.customArtSuffix}"}.orEmpty()
        val prompt = listOf(extra, shot.imagePrompt, era.trim().takeIf { it.isNotBlank() }?.let { "时代与环境材质：$it" },
            "画风要求：${style.artPrompt}", if (shot.shotType == "scene") "纯空景，无人物、无人物局部肢体、无文字界面" else "无人为文字和水印")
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
            if(current.status!="GENERATING"&&!visual.claimShot(shot.id))error("分镜状态已变更")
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
        val shot=visual.chapterCues(book,source,chapter).shots.firstOrNull{para in it.startLine..it.endLine}
        if(!cardId.isNullOrBlank())portraits.scheduleChapter(book,chapter,listOf(cardId),priority=ImageTaskPriority.P1_LIVE)
        if(shot!=null) {
            val present=runCatching{RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson)}.getOrDefault(emptyList())
            scheduleChapterVisuals(book,source,chapter,(listOfNotNull(cardId)+present).distinct(),priority=ImageTaskPriority.P1_LIVE,onlyShotId=shot.id)
        }
    }
    suspend fun clearBookImages(book:String) {
        scheduler.cancelBook(book)
        visual.clearAiImageFiles(book).forEach(storage::delete)
    }
}
