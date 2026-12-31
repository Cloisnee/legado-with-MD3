package io.legado.app.data.repository

import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.readaloud.*
import io.legado.app.domain.model.readaloud.cards.CardDocument
import io.legado.app.domain.model.readaloud.spanOverrideKey
import io.legado.app.help.readaloud.cardfirst.CardSegmentMerger
import io.legado.app.help.readaloud.voice.VoiceRefAudioProcessor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Only the confirmation is exposed. File paths, credentials and the undo journal never reach UI state. */
@ConsistentCopyVisibility
data class DeleteImpact internal constructor(
    val book: String, val requested: List<String>, val affected: List<String>, val token: String,
    val lines: Int, val base: Int, val appearances: Int, val emotions: Int, val voices: Int,
    val shots: Int, val files: Int, val audio: Int, val cloud: Int, val shared: Int, val tasks: Int,
    val chapters: List<String>, val merged: List<String>, val missing: Int, val selectedNames: List<String>,
) {
    val title get() = "永久删除 ${affected.size} 个角色？"
    val description get() = buildString {
        appendLine("原文和台词保留，历史台词改为未指定角色，改用默认对白音。此操作无法撤销。")
        appendLine("所选角色：${selectedNames.joinToString("、")}")
        if (merged.isNotEmpty()) appendLine("含已合并来源：${merged.joinToString("、")}")
        appendLine("受影响 ${chapters.size} 章 · $lines 条对白 · $shots 个分镜待重新规划")
        appendLine("基准 $base 张 + 演进 $appearances 张 + 情绪 $emotions 张，共 ${base+appearances+emotions} 张")
        appendLine("声线 $voices 条 · 本地专属文件 $files 项 · 需重新缓存 $audio 条")
        appendLine("共享保留 $shared 项 · 待清云槽 $cloud 个 · 待取消任务 $tasks 个")
        if (missing > 0) appendLine("$missing 项原资源不可用，不能恢复声音")
        append(chapters.joinToString("\n"))
    }
}

/** A newly computed preview is not consent. Only a new explicit confirmation can use it. */
internal class StaleDeletion(val current: DeleteImpact) : IllegalStateException("资产已变化，请重新确认")

internal fun String.ids(): List<String> = RaJsonCodec.decode(this)
internal fun String.cardDoc(): CardDocument = RaJsonCodec.decode(this)
private fun CardDocument.involves(ids: Set<String>) = voiceFrom in ids || relations.any { it.targetId in ids }
private val pointerKeys = setOf("voiceFrom", "voiceFromCardId", "newCardId", "sourceCardId", "targetCardId", "internalId",
    "characterId", "owner", "newCard", "lowCardId", "highCardId", "fromCardId", "toCardId", "localId", "sourceId", "targetId", "cardId")

/** Never search-and-replace literary text. Inspect only structured id fields and nested snapshots. */
internal fun payloadReferences(value: Any?, ids: Set<String>): Boolean = when (value) {
    is JSONObject -> value.keys().asSequence().any { k ->
        val v = value.opt(k)
        when {
            k in pointerKeys -> v is String && v in ids
            k in setOf("cardIdsJson", "presentCardIdsJson", "cardIds") -> JSONArray(requireNotNull(v).toString()).let { arr -> (0 until arr.length()).any { arr.optString(it) in ids } }
            k.endsWith("Json") && v is String && v.startsWith('{') -> payloadReferences(JSONObject(v),ids)
            else -> payloadReferences(v,ids)
        }
    }
    is JSONArray -> (0 until value.length()).any { payloadReferences(value.opt(it),ids) }
    else -> false
}

internal fun ExportBookV8.identityClosure(request: List<String>): Set<String> {
    require(request.isNotEmpty() && request.toSet().size == request.size) { "请选择同一本书中的角色，不可重复" }
    val all = cards.associateBy { it.internalId }
    require(request.all { all[it]?.bookKey == bookKey && all[it]?.status == "ACTIVE" }) { "角色已不存在、已合并或不属于本书" }
    val ids = request.toMutableSet()
    val reverse = cardRedirects.groupBy { it.toCardId }
    val queue = ArrayDeque(request)
    while (queue.isNotEmpty()) reverse[queue.removeFirst()].orEmpty().forEach { if (ids.add(it.fromCardId)) queue.add(it.fromCardId) }
    return ids
}

internal class ActorRemoval(private val db: AppDatabase, val data: ExportBookV8, val ids: Set<String>) {
    private val b = data.bookKey
    private val cards = db.characterCardDao
    private val builds = db.raBuildDao
    private val history = db.raPlanADao
    private val allIds = ids + data.cards.filter { it.internalId in ids }.map { it.cardId }
    private val byVoice = data.cardVoices.associateBy { it.internalCardId }
    private val sources = data.cardVoices.filter { it.internalCardId in ids }
    private val survivors = data.cardVoices.filterNot { it.internalCardId in ids }
    val lines = data.segments.filter { it.characterId in ids }
    val shots = data.storyboardShots.filter { it.presentCardIdsJson.ids().any(ids::contains) }
    val plans = (shots.map { it.analysisId } + lines.map { it.analysisId }).toSet()
    val cacheChapters = lines.map { it.chapterIndex }.toSortedSet()
    val planChapters = cacheChapters + shots.map { it.chapterIndex }
    val images = data.visualAssets.filter { it.internalCardId in ids }
    val foreign = survivors.filter { v -> v.voiceFromCardId in ids || v.localRefPath.isNotBlank() && sources.any { it.localRefPath==v.localRefPath } }
    private val refPaths = sources.map { it.localRefPath }.filter(String::isNotBlank).toSet()
    // Deleting a borrower does not move a living owner's reference. If the root is
    // removed, only then promote a stable surviving borrower and relocate the sample.
    private val stillOwned = survivors.filter { it.voiceFromCardId == null && it.localRefPath in refPaths }
        .map { it.localRefPath }.toSet()
    val move = survivors.filter { it.localRefPath in refPaths && it.localRefPath !in stillOwned }.groupBy { it.localRefPath }.mapValues { (_,v) -> v.minBy { it.internalCardId }.internalCardId }
    private val lostVoice = survivors.filter { it.voiceFromCardId in ids }.groupBy { it.voiceFromCardId }.mapValues { (_,v) -> v.minBy { it.internalCardId }.internalCardId }
    private val changes = data.cardChanges.filter { it.internalCardId in ids || payloadReferences(JSONObject(it.beforeJson),allIds) || payloadReferences(JSONObject(it.afterJson),allIds) }
    private val killedOverrides = data.userOverrides.filter { it.subjectKey in ids || (it.fieldKey.startsWith("cannot") || it.fieldKey.startsWith("different") || it.fieldKey.startsWith("voiceFrom")) &&
        (it.value in allIds || it.fieldKey.substringAfter(':') in allIds) }
    private val invalidRows = data.chapterCards.filter { it.cardIdsJson.ids().any(ids::contains) || payloadReferences(JSONObject(it.tempMapJson),ids) }
    val chapters = (data.cardVersions.filter { it.internalCardId in ids || it.cardDocumentJson.cardDoc().involves(ids) }.map { it.chapterIndex } +
        changes.map { it.chapterIndex } + invalidRows.map { it.chapterIndex } + images.map { it.effectiveChapter } + planChapters +
        data.cardLinks.filter { it.lowCardId in ids || it.highCardId in ids }.map { it.sourceChapter } +
        data.cardRedirects.filter { it.fromCardId in ids || it.toCardId in ids }.map { it.createdChapter } +
        data.segmentOverrides.filter { it.characterId in ids }.map { it.chapterIndex } +
        data.cards.filter { it.internalId in lostVoice.values || it.cardDocumentJson.cardDoc().involves(ids) }.map { it.currentChapter }).filter { it>=0 }.toSortedSet()

    suspend fun slots() = sources.filter { v -> v.cloudVoiceId.isNotBlank() && survivors.none { it.cloudVoiceId==v.cloudVoiceId && it.designProviderId==v.designProviderId } &&
        cards.sharedCloudCount(b,v.designProviderId,v.cloudVoiceId)==0 }.map { it.designProviderId to it.cloudVoiceId }.distinct()

    fun files(root: File): List<File> {
        val allowed = listOf("data/portraits/$b/","data/audio/$b/voices/","data/visual/$b/")
        fun managed(path: String): File? {
            if (path.isBlank()) return null
            val relative=path.removePrefix(root.absolutePath+"/")
            if (allowed.none(relative::startsWith)) return null
            val f=File(root,relative)
            require(f.canonicalFile==f.absoluteFile) { "媒体路径异常" }
            return f.takeIf(File::isFile)
        }
        val keep = (data.visualAssets.filterNot { it in images }.map { it.filePath } + data.storyboardShots.filterNot { it in shots && it.modelId != "user" }.map { it.imagePath } +
            data.cards.filterNot { it.internalId in ids }.map { it.portraitPath }).mapNotNull(::managed).toSet()
        return ((refPaths - stillOwned) + images.map { it.filePath } + shots.filterNot { it.modelId=="user" }.map { it.imagePath } +
            data.cards.filter { it.internalId in ids }.map { it.portraitPath } + ids.map { "data/portraits/$b/$it.webp" })
            .mapNotNull(::managed).filterNot { it in keep }.distinct().sortedBy { it.path }
    }

    private fun retained(owner: String, prior: String?): String? {
        if (prior !in ids) return prior
        val inherited = byVoice[prior]?.voiceFromCardId?.takeIf { it !in ids && it != owner }
        return inherited ?: lostVoice[prior]?.takeUnless { it==owner }
    }
    private fun document(owner: String, raw: String): String {
        val d=raw.cardDoc()
        if (!d.involves(ids)) return raw
        return RaJsonCodec.encode(d.copy(voiceFrom=retained(owner,d.voiceFrom),relations=d.relations.filterNot { it.targetId in ids }))
    }

    private suspend fun stripHistory() {
        val events=history.events(b,Int.MAX_VALUE).filterNot { it.op=="CARD_NUMBER" || it.op=="ASSET_COMMIT" }
        val affected = (allIds + changes.map { it.id } + invalidRows.map { it.cardBuildId } + lines.map { it.id }).toMutableSet()
        val removed=events.filter { e -> listOf(e.localId,e.sourceId,e.targetId).any(affected::contains) ||
            payloadReferences(JSONObject(e.beforeJson),allIds) || payloadReferences(JSONObject(e.afterJson),allIds) }.mapTo(linkedSetOf()) { it.id }
        do {
            val previous=removed.size
            affected.addAll(removed)
            events.filter { e -> e.revertedBy in removed || (e.evidenceIds.ids()+e.dependencyIds.ids()).any(affected::contains) }.forEach { removed.add(it.id) }
        } while (previous!=removed.size)
        removed.forEach { history.deleteEvent(b,it) }
        changes.forEach { cards.deleteChange(b,it.id) }
        data.cardChanges.filter { it !in changes && it.revertedBy in affected }.forEach { cards.insertChange(it.copy(revertedBy="")) }
        killedOverrides.forEach { history.deleteOverride(b,it.id) }
        history.deleteBookCheckpoints(b)
        for (a in data.analyses) if (a.observationJson.isNotBlank() && (a.id in plans ||
                payloadReferences(org.json.JSONTokener(a.observationJson).nextValue(),allIds))) builds.upsertAnalysis(a.copy(observationJson=""))
    }

    private suspend fun unassign() {
        val overrides = data.segmentOverrides.groupBy { it.analysisId }
        val cuts = data.slices.groupBy { it.analysisId }
        val sources = data.analyses.associateBy { it.id }
        data.segmentOverrides.filter { it.characterId in ids }.forEach { builds.upsertOverride(it.copy(characterId=null)) }
        for (line in lines) {
            val key = spanOverrideKey(line.text,line.start,line.end)
            val a = sources.getValue(line.analysisId)
            val local = overrides[a.id].orEmpty().filter { it.sourceKey == a.sourceKey && it.contentHash == a.contentHash && it.paragraphIndex == line.paragraphIndex }
            val prior = local.singleOrNull { it.start == line.start && it.end == line.end && it.textHash == key }
            val narrator = prior?.narrator==true || line.roleType=="narrator"
            val replacement = prior?.characterId?.takeUnless { it in ids || narrator }
            val name = if (narrator) "" else data.cards.firstOrNull { it.internalId==replacement }?.displayName ?: "未指定角色"
            builds.upsertSegments(listOf(line.copy(characterId=replacement,roleType=if(narrator) "narrator" else "character",
                surfaceName=name,voiceEffect="",source="user",updatedAt=System.currentTimeMillis())))
            val numbers=CardSegmentMerger.sliceNos(line)
            val units=cuts[a.id].orEmpty().filter { it.sliceNo in numbers && it.paragraphIndex==line.paragraphIndex &&
                it.start>=line.start && it.end<=line.end && it.contentHash==a.contentHash }
            if (numbers.size>1) check(units.size==numbers.size && units.sortedBy { it.sliceNo }.joinToString("") { it.text }==line.text) { "合并对白原始切片不符" }
            val targets = units.map { Triple(it.start,it.end,spanOverrideKey(it.text,it.start,it.end)) } + Triple(line.start,line.end,key)
            for ((start,end,hash) in targets.distinct()) {
                val old = local.singleOrNull { it.start == start && it.end == end && it.textHash == hash }
                if (old!=null && old.characterId !in ids && old!==prior) continue
                builds.upsertOverride(RaSegmentOverrideEntity(b,line.chapterIndex,line.paragraphIndex,hash,replacement,narrator,
                    sourceKey=a.sourceKey,contentHash=a.contentHash,analysisId=a.id,start=start,end=end))
            }
        }
        for (id in lines.map { it.analysisId }.distinct()) {
            val a = requireNotNull(builds.getAnalysisById(id))
            val original = PublicationProof.read(cuts.getValue(id))
            val plan = "line_$id"
            val rows = builds.segments(id)
            val assigned = rows.mapNotNull { it.id.takeIf { _ -> it.characterId != null } }.toSet()
            val perf = db.raDirectionDao.lines(plan).filter { it.segmentId in assigned }
            db.raDirectionDao.purgeLines(listOf(plan))
            if (perf.isNotEmpty()) db.raDirectionDao.upsertLines(perf)
            builds.upsertAnalysis(a.copy(scriptDigest = PublicationProof.script(id,original,rows,perf),
                presenceJson = RaJsonCodec.encode(SpokenPresence.derive(a,rows))))
        }
        for (s in shots) {
            val user = s.modelId=="user"
            db.raVisualDao.saveShots(listOf(s.copy(presentCardIdsJson=RaJsonCodec.encode(s.presentCardIdsJson.ids().filterNot(ids::contains)),
                imagePrompt="",imagePath=if(user) s.imagePath else "",modelId=if(user) "user" else "",
                status=if(user) s.status else "STALE",failReason="演员变更，请重新规划",updatedAt=System.currentTimeMillis())))
        }
        plans.forEach { db.raDirectionDao.stalePlaybackPlan(it,System.currentTimeMillis()) }
    }

    suspend fun apply(repath: Map<String,String>) {
        data.checkRuntime()
        stripHistory()
        unassign()
        for (v in foreign) {
            val path = repath[v.localRefPath] ?: v.localRefPath
            cards.upsertVoice(v.copy(voiceFromCardId=retained(v.internalCardId,v.voiceFromCardId),localRefPath=path,
                source=if (v.voiceFromCardId in ids && retained(v.internalCardId,v.voiceFromCardId)==null) "inherited" else v.source))
        }
        data.cards.filterNot { it.internalId in ids }.forEach { row ->
            val next=document(row.internalId,row.cardDocumentJson)
            if(next!=row.cardDocumentJson) cards.saveExistingCard(row.copy(cardDocumentJson=next,cardRevision=row.cardRevision+1))
        }
        data.cardVersions.filterNot { it.internalCardId in ids }.forEach { row ->
            val next=document(row.internalCardId,row.cardDocumentJson)
            val prior = row.priorDocumentJson.let { if (it.isBlank()) it else document(row.internalCardId,it) }
            if(next!=row.cardDocumentJson || prior!=row.priorDocumentJson) cards.upsertVersion(row.copy(cardDocumentJson=next,priorDocumentJson=prior))
        }
        for (c in data.originals) {
            val mapping = JSONObject(c.tempMapJson)
            mapping.keys().asSequence().toList().filter { payloadReferences(mapping.getJSONObject(it), ids) }.forEach(mapping::remove)
            val graph = RaJsonCodec.decode<Map<String,List<List<String>>>>(c.graphJson).mapValues { (_, edges) ->
                edges.filterNot { pair -> pair.any(ids::contains) }
            }
            check(db.chapterCardDao.redactOriginal(c.copy(cardIdsJson=RaJsonCodec.encode(c.cardIdsJson.ids().filterNot(ids::contains)),
                tempMapJson=mapping.toString(),graphJson=RaJsonCodec.encode(graph),
                dependenciesJson=RaJsonCodec.encode(RaJsonCodec.decode<PublicationInputs>(c.dependenciesJson).without(ids)))) == 1)
        }
        for (root in data.builds) {
            val prior = RaJsonCodec.decode<List<ReviewReason>>(root.reviewReasons)
            val kept = prior.filterNot { it.id in ids }
            if (prior != kept) builds.upsertBuild(root.copy(reviewReasons = RaJsonCodec.encode(kept)))
        }
        for (c in invalidRows) {
            val mapping=JSONObject(c.tempMapJson)
            mapping.keys().asSequence().toList().filter { payloadReferences(mapping.getJSONObject(it),ids) }.forEach(mapping::remove)
            db.chapterCardDao.upsert(c.copy(cardIdsJson=RaJsonCodec.encode(c.cardIdsJson.ids().filterNot(ids::contains)),
                tempMapJson=mapping.toString(),s1Fingerprint="",s2Fingerprint=""))
        }
        images.sortedByDescending { it.appearanceVersion*2 + if (it.kind=="portrait_emotion") 1 else 0 }.forEach { db.raVisualDao.deleteAsset(it.id) }
        data.cardRedirects.filter { it.fromCardId in ids || it.toCardId in ids }.forEach { cards.deleteRedirect(b,it.fromCardId) }
        ids.forEach { id ->
            currentCoroutineContext().ensureActive()
            cards.deleteLinksOfCard(b,id); cards.deleteActorVersions(b,id); cards.deleteVoice(id); cards.deleteCard(id)
        }
    }
}

/** The journal is on the same volume. Room commits a marker atomically with the removal.
 * A crash before that commit restores the old names. Committed trash is never visible to ZIP. */
internal class RemovalJournal(private val root: File, private val book: String, private val db: AppDatabase) {
    private val folder=File(root,"data/.asset-removal/$book")
    private val op=UUID.randomUUID().toString()
    private val dir=File(folder,op)
    private val manifest=File(dir,"moves.json")
    private val moves=mutableListOf<Pair<File,File>>()
    init { require(BookMedia.validBook(book) && folder.canonicalFile==folder.absoluteFile) }
    private fun safe(file:File) = file.absoluteFile==file.canonicalFile && listOf("audio","visual","portraits").any {
        file.path==File(root,"data/$it/$book").path || file.path.startsWith(File(root,"data/$it/$book").path+File.separator) }
    fun stage(obsolete: List<File>, transfer: Map<String,String>) {
        check(dir.mkdirs()) { "无法创建删除暂存目录" }
        val list=JSONArray()
        obsolete.distinct().forEachIndexed { n, old ->
            val destination=transfer[old.relativeTo(root).path]?.let { File(root,it) } ?: File(dir,"trash-$n")
            require(safe(old) && old.exists() && !destination.exists() && (destination.parentFile==dir || safe(destination))) { "暂存路径冲突" }
            moves.add(old to destination)
            list.put(JSONArray().put(old.relativeTo(root).path).put(destination.relativeTo(root).path))
        }
        require(transfer.keys.all { File(root,it) in obsolete }) { "共享参考音丢失，已取消删除" }
        require(moves.map { it.second }.distinct().size == moves.size) { "暂存路径冲突" }
        VoiceRefAudioProcessor.publish(manifest,list.toString().encodeToByteArray())
        // 同卷移动，不用可能替换现有目标的 renameTo。目录由书锁保护。
        moves.forEach { (from,to) -> Files.move(from.toPath(),to.toPath()) }
    }
    suspend fun mark() {
        check(manifest.isFile) { "暂存凭据丢失" }
        db.raPlanADao.upsertEvent(RaIdentityEventEntity(op,book,"ASSET_COMMIT",source="SYSTEM"))
        check(committed()) { "删除提交凭据丢失" }
    }
    suspend fun committed(): Boolean = db.raPlanADao.event(book, op)?.op == "ASSET_COMMIT"
    private fun restore(old: File, staged: File) {
        check(old.exists() != staged.exists()) { "暂存还原未完成" }
        if (staged.exists()) Files.move(staged.toPath(),old.toPath())
    }
    suspend fun rollback() = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
        if (manifest.isFile) {
            if (committed()) return@withContext
            moves.asReversed().forEach { (old,new) -> restore(old,new) }
            check(manifest.delete()) { "暂存恢复凭据未清理" }
        }
        dir.delete()
        Unit
    }
    suspend fun recover(): Int {
        var remaining=0
        for (item in folder.listFiles().orEmpty()) {
            if (item.canonicalFile!=item.absoluteFile || !item.isDirectory) continue
            val log=File(item,"moves.json")
            if (!log.isFile) continue
            try {
                val committed=db.raPlanADao.event(book,item.name)?.op=="ASSET_COMMIT"
                val rows=JSONArray(log.readText())
                for (i in (rows.length()-1) downTo 0) {
                    val pair=rows.getJSONArray(i)
                    val old=File(root,pair.getString(0));val new=File(root,pair.getString(1))
                    require(safe(old) && new.absoluteFile==new.canonicalFile && (new.parentFile==item || safe(new)))
                    if (!committed) restore(old,new)
                    else if (new.parentFile==item) {
                        if (new.exists()) check(new.deleteRecursively())
                    } else check(new.exists()) { "文件去向待核对" }
                }
                check(log.delete()); item.delete()
                if (committed) db.raPlanADao.deleteEvent(book,item.name)
            } catch (e:kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { remaining++ }
        }
        return remaining
    }
}
