package io.legado.app.help.readaloud.cardfirst

import io.legado.app.support.importBooksZip
import android.app.Application
import io.legado.app.data.entities.readaloud.*
import io.legado.app.data.repository.*
import io.legado.app.domain.model.readaloud.*
import io.legado.app.domain.model.readaloud.cards.*
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.toDomain
import io.legado.app.help.readaloud.playback.SpeechVoiceSource
import io.legado.app.support.CardFirstIntegrationFixture
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

/** The fixture contains only anonymous relationship edges. Build real rows, not an oracle
 * or an export projection of the expected results. Each case starts at the original graph. */
internal class AnonymousBook(private val shape: JSONObject) {
    val key = "matrix" + shape.getString("fixture").last()
    val source = "source_$key"
    private val size = shape.getInt("chapterCount")
    private fun JSONArray.rows() = List(length()) { getJSONObject(it) }
    private fun JSONArray.names() = List(length()) { getString(it) }
    private val actors = shape.getJSONArray("cards").rows()
    private val chapters = shape.getJSONArray("chapters").rows()
    private fun id(label: String) = "${key}_$label"
    private fun hash(ch: Int) = "body_${key}_$ch"
    private fun batch(ch: Int) = "cards_${java.util.UUID.nameUUIDFromBytes(id("batch$ch").toByteArray())}"
    private fun display(label: String) = "演员${label.drop(1)}"
    private fun JSONObject.history() = getJSONArray("versionChapters").let { a -> List(a.length()) { a.getInt(it) } }
    val deletes = actors.associate { it.getString("deleteCase") to id(it.getString("id")) }
    val cases = buildList {
        val first = deletes.keys.first().drop(1).toInt() - 1
        add(Triple(first,"original",-1))
        deletes.keys.forEach { add(Triple(it.drop(1).toInt(),"actor",-1)) }
        // TSV uses 1-based chapter arguments; chapter indexes below start at 0.
        for (operation in listOf("light","rollback")) for (n in 1..this@AnonymousBook.size) add(Triple(first+this.size,operation,n-1))
    }
    private fun chapterCast(ch: Int) = actors.filter { ch in it.history() }.map { it.getString("id") }
    private fun words(ch: Int): List<Pair<String?, String>> = buildList {
        val chapter = chapters[ch]
        chapterCast(ch).forEach { who ->
            if (key!="matrix3" || who!="c4" || ch!=1) add(null to "${display(who)}在第${ch+1}章到场。")
        }
        val counts = chapter.getJSONObject("dialogueCounts")
        counts.keys().asSequence().sorted().forEach { who ->
            repeat(counts.getInt(who)) { add(who to "「${display(who)}，第${it+1}句。」") }
        }
        while (this.size < chapter.getJSONArray("castOfShots").length()) add(null to "远处传来脚步声。")
    }
    fun model(user: Boolean = false): ExportBookV8 {
        val assets = shape.getJSONArray("images").rows().map { im ->
            val tag = im.getString("asset")
            val kind = im.getString("kind")
            RaVisualAssetEntity(id(tag),key,kind,id(im.getString("owner")),im.getInt("version"),im.getInt("effective"),
                if (kind=="portrait_emotion") "表情$tag" else "平静", "ink", promptText="单人特写",
                referenceAssetId=if (im.isNull("parent")) null else id(im.getString("parent")),status="READY",
                source=if (user && kind=="portrait_base") "user" else "ai",filePath="data/visual/$key/portraits/$tag.png")
        }
        val versions = mutableListOf<RaCardVersionEntity>()
        val changes = mutableListOf<RaCardChangeEntity>()
        val voices = mutableListOf<RaCardVoiceEntity>()
        val locked = mutableListOf<RaUserOverrideEntity>()
        val heads = actors.mapIndexed { index, raw ->
            val label = raw.getString("id")
            val owner = id(label)
            val name = display(label)
            val cardId = CardIds.official(index+1)
            val local = raw.getBoolean("hasLocalRef")
            val manual = raw.getBoolean("voiceLockOnly")
            voices += if (local) RaCardVoiceEntity(owner,key,voiceMode="design_local",source="design",
                localRefPath="data/audio/$key/voices/$owner.mp3",refTranscript="一段完整的参考稿。")
                else RaCardVoiceEntity(owner,key,voiceTag="pool-$label")
            if (manual) locked += RaUserOverrideEntity(id("lock$label"),key,owner,"voiceDesign","手动声音描述",locked=true)
            var doc = ""
            for (ch in raw.history()) {
                val pos = words(ch).indexOfFirst { it.first==null && it.second.startsWith("${name}在") }
                if (pos>=0) {
                    val refs=listOf(CardRef(key,source,ch,hash(ch),pos+1,batch(ch)))
                    fun fact(s: String) = CardFact(s,"正文定位",refs)
                    doc=RaJsonCodec.encode(CardDocument(CardBase(fact(name),fact("核心"),fact("男"),fact("青年"),bodyForm=fact("人形")),
                        summary=CardText("$name 到场。",refs),portraitDesign="单人特写",portraitSource="模型",
                        voiceDesign=if (manual) "手动声音描述" else "声音描述",voiceSource=if (manual) "手动" else "模型",
                        chapterPresence=listOf(ChapterPresence("出场","S1",refs,"原文出场"))))
                    changes += RaCardChangeEntity(id("event_${label}_$ch"),key,owner,ch,"APPEAR",reason="出场 · 原文出场",
                        refsJson=RaJsonCodec.encode(refs),requestKey=batch(ch))
                } else doc=RaJsonCodec.encode(doc.cardDoc().copy(chapterPresence=emptyList()))
                versions += RaCardVersionEntity(id("ver_${label}_$ch"),key,owner,cardId,ch,batch(ch),name,"核心","男","青年",cardDocumentJson=doc)
            }
            RaCardEntity(owner,key,cardId,index+1,name,cardDocumentJson=doc,firstChapter=raw.getInt("first"),
                lastChapter=raw.getInt("last"),currentChapter=raw.getInt("last"),userEdited=raw.getBoolean("userEdited"),
                appearanceCount=changes.count { it.internalCardId==owner },portraitPath=assets.single { it.internalCardId==owner && it.kind=="portrait_base" }.filePath)
        }
        val roster = mutableListOf<RaChapterCardsEntity>()
        val builds = mutableListOf<RaChapterBuildEntity>()
        val analyses = mutableListOf<RaChapterAnalysisEntity>()
        val cuts = mutableListOf<RaChapterSliceEntity>()
        val lines = mutableListOf<RaSegmentEntity>()
        val directions = mutableListOf<RaDirectionLineEntity>()
        val plans = mutableListOf<RaDirectionPlanEntity>()
        val shots = mutableListOf<RaStoryboardShotEntity>()
        val audio = mutableListOf<RaDirectionAudioEntity>()
        for (chapter in chapters) {
            val ch = chapter.getInt("index")
            val analysis = "script_${java.util.UUID.nameUUIDFromBytes(id("script$ch").toByteArray())}"
            val plan = id("plan$ch")
            val performance = "line_$analysis"
            val ids = chapterCast(ch).map(::id)
            val mapping = JSONObject()
            ids.forEachIndexed { i, who -> mapping.put("临时编号_${i+1}",JSONObject().put("internalId",who)
                .put("cardId",heads.single { it.internalId==who }.cardId)) }
            roster += RaChapterCardsEntity(id("roster$ch"),key,source,ch,hash(ch),batch(ch),RaJsonCodec.encode(ids),mapping.toString(),status="CARDS_READY")
            builds += RaChapterBuildEntity(key,source,ch,hash(ch),"SCRIPT_READY",analysis,cardBuildId=batch(ch))
            analyses += RaChapterAnalysisEntity(analysis,key,source,ch,hash(ch),"cards_v1.0","RESOLVED",batchId=batch(ch),cardBuildId=batch(ch))
            plans += RaDirectionPlanEntity(plan,analysis,key,ch,"PLAYBACK_BASE","READY")
            plans += RaDirectionPlanEntity(performance,analysis,key,ch,"LINE_PERFORMANCE","READY")
            audio += RaDirectionAudioEntity(plan,0,"sfx",tag="推门声",delayMs=300)
            var position=0
            val texts=words(ch)
            texts.forEachIndexed { p,(who,text) ->
                val n=p+1
                val cut = RaChapterSliceEntity(batch(ch),key,ch,n,p,0,0,text.length,text,contentHash=hash(ch),splitterVersion=ChapterSlicer.VERSION)
                cuts += cut; cuts += cut.copy(analysisId=analysis,publishGen=analysis.substringAfter('_'))
                val line = RaSegmentEntity(id("${ch}_$n"),analysis,key,ch,p,0,text.length,position,text,
                    if (who==null) "narrator" else "character",p,who?.let(::id),who?.let(::display).orEmpty(),
                    sliceNoStart=n,sliceNoEnd=n,sliceNosJson="[$n]")
                lines += line; position += text.length+1
                if (who!=null) directions += RaDirectionLineEntity(performance,line.id,"平静")
            }
            val cast = chapter.getJSONArray("castOfShots")
            for (i in 0 until cast.length()) {
                val n=i+1
                val last=if (n==cast.length()) texts.size else n
                shots += RaStoryboardShotEntity(id("shot_${ch}_$n"),plan,analysis,key,ch,n,n,last,n,last,
                    sceneName="镜头$n",presentCardIdsJson=RaJsonCodec.encode(cast.getJSONArray(i).names().map(::id)),
                    imagePrompt="全景",styleCardId="ink",status="READY",imagePath="data/visual/$key/shots/shot_${ch}_$n.png")
            }
        }
        return ExportBookV8(key,heads.size,listOf(RaBookIdentityEntity("https://example.invalid/$key",key,source,"合成书")),
            heads,versions,roster,cardVoices=voices,cardChanges=changes,builds=builds,analyses=analyses,slices=cuts,
            segments=lines,directionPlans=plans,directionLines=directions,directionAudio=audio,userOverrides=locked,
            visualStyles=listOf(RaBookVisualStyleEntity(id("era"),key,0,"ink","现代")),storyboardShots=shots,visualAssets=assets).fixtureEvidence()
            .also { assertNull(it.validateForImport()) }
    }
    companion object {
        fun fixtures(): List<AnonymousBook> {
            val raw=AnonymousBook::class.java.getResourceAsStream("/r2/Z_三书脱敏关系骨架.json")!!.bufferedReader().use { it.readText() }
            val books=JSONObject(raw).getJSONArray("books")
            return List(books.length()) { AnonymousBook(books.getJSONObject(it)) }
        }
        val all = BookZipExportOptions(true,true,true,true)
        private val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
        private val frames = requireNotNull(AnonymousBook::class.java.getResourceAsStream("/r3/quiet.mp3")).use { it.readBytes() }
        suspend fun seed(f: CardFirstIntegrationFixture, vararg books: ExportBookV8) {
            val files=books.map { b ->
                b.checkRuntime()
                val k=b.bookKey
                val paths=b.cardVoices.map { it.localRefPath }+b.visualAssets.map { it.filePath }+b.storyboardShots.map { it.imagePath }+
                    b.builds.map { "data/audio/$k/${it.chapterIndex+1}/0001_demo.mp3" }
                paths.filter(String::isNotBlank).forEach { path ->
                    File(f.base,path).apply { parentFile!!.mkdirs(); writeBytes(if (path.endsWith("mp3")) frames else png) }
                }
                BookZipSnapshot(b,BookMedia.collect(f.base,b,all))
            }
            val out=ByteArrayOutputStream()
            files.writeZip(out)
            install(f,out)
            books.forEach { b ->
                val d=File(f.base,"data/visual/${b.bookKey}/portraits")
                File(d,"orphan.png").writeBytes(png)
                val loaded=f.maintenance.snapshot(b.bookKey)
                loaded.checkRuntime();assertEquals(b.cards.size,loaded.cards.size)
                assertEquals(b.cardVersions.toSet(),loaded.cardVersions.toSet());assertEquals(b.segments.toSet(),loaded.segments.toSet())
            }
        }
        suspend fun install(f: CardFirstIntegrationFixture, out: ByteArrayOutputStream) {
            val result=f.maintenance.importBooksZip(out.toByteArray().inputStream())
            assertTrue(result.second,result.first)
        }
        suspend fun export(f: CardFirstIntegrationFixture, keys: List<String>, opts: BookZipExportOptions): ByteArrayOutputStream {
            val out=ByteArrayOutputStream()
            assertEquals(keys.size,f.maintenance.exportBooksZip(keys,out,opts))
            out.manifest().books.forEach { b ->
                assertNull(b.validateForImport());BookMedia.validate(b)
                assertFalse(b.mediaSha256.keys.any { "orphan" in it || "part_" in it })
            }
            return out
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(application=Application::class,sdk=[35])
class AssetMatrixRoomTest {
    private suspend fun replay(f: CardFirstIntegrationFixture, b: ExportBookV8) {
        val source=object: SpeechVoiceSource {
            fun voice(id:String)=ReadAloudVoice(id,"fixture",id,id,id)
            override suspend fun byTag(tag:String) = voice(tag)
            override suspend fun narrator() = voice("narration")
            override suspend fun defaultDialog(gender:String,seed:Int) = voice("dialog:$gender")
        }
        for (lines in b.segments.groupBy { it.analysisId }.values) {
            val plan=BuildSpeechPlanUseCase(f.room.cards,source)(b.bookKey,lines.map { it.toDomain() })
            assertEquals(lines.size,plan.size)
            lines.zip(plan).forEach { (line,item) ->
                val cue=ReadAloudPlaybackCue(line.text,line.chapterPosition,line.chapterPosition+line.text.length,line.paragraphIndex,
                    item.voice,item.fallbackVoices,item.segment.roleType,item.segment.characterId)
                val routed=SpeechVoiceRouter.route(cue,setOf("fixture"),SpeechEngineRoute("fixture","wrong"))
                assertFalse(routed.usedFallback)
                when {
                    line.roleType=="narrator" -> assertEquals("narration",routed.voice?.id)
                    line.characterId==null -> {
                        assertEquals("dialog:",routed.voice?.id);assertEquals("未指定角色",item.characterDisplayName)
                        assertTrue(item.fallbackVoices.isEmpty());assertEquals(SpeechRoleType.Character,cue.roleType)
                    }
                    else -> {
                        val binding=b.cardVoices.single { it.internalCardId==line.characterId }
                        assertEquals(binding.voiceTag.ifBlank { "dialog:男" },routed.voice?.id)
                        assertEquals(b.cards.single { it.internalId==line.characterId }.displayName,item.characterDisplayName)
                    }
                }
            }
        }
    }
    private suspend fun apply(f: CardFirstIntegrationFixture, book: AnonymousBook, case:String, op:String, ch:Int): ExportBookV8 {
        val m=f.maintenance
        val k=book.key
        val before=m.snapshot(k)
        val target=book.deletes[case]
        when (op) {
            "actor" -> {
                val preview=m.previewDelete(k,listOf(requireNotNull(target)))
                assertEquals(before.segments.count { it.characterId==target },preview.lines)
                assertEquals(before,m.snapshot(k));assertEquals(1,preview.base)
                assertTrue(m.confirmDelete(preview).startsWith("已删除"))
            }
            "rollback","light" -> m.deleteChapters(k,book.source,listOf(ch),ch.takeIf { op=="rollback" })
            "original" -> Unit
            else -> error(op)
        }
        val after=m.snapshot(k)
        after.checkRuntime();assertEquals(before.cardNumberHighWaterMark,after.cardNumberHighWaterMark)
        assertEquals(before.identities,after.identities)
        val surviving=before.segments.filterNot { op=="rollback" && it.chapterIndex>=ch || op=="light" && it.chapterIndex==ch }
        assertEquals(surviving.map { it.id to it.text },after.segments.map { it.id to it.text })
        if (target!=null) {
            assertEquals(before.cards.filterNot { it.internalId==target },after.cards)
            assertTrue(after.visualAssets.none { it.internalCardId==target })
            assertTrue(after.cardVoices.none { it.internalCardId==target })
            assertTrue(after.cardVersions.none { it.internalCardId==target })
            val removed=before.segments.filter { it.characterId==target }.map { it.id }
            assertEquals(removed,after.segments.filter { it.characterId==null && it.roleType=="character" && it.surfaceName=="未指定角色" }.map { it.id })
            assertEquals(removed.size,after.segmentOverrides.count { !it.narrator && it.characterId==null })
            assertEquals(before.segments.filterNot { it.id in removed },after.segments.filterNot { it.id in removed })
            before.visualAssets.filter { it.internalCardId==target }.forEach { assertFalse(File(f.base,it.filePath).exists()) }
            assertTrue(after.storyboardShots.none { target in it.presentCardIdsJson.ids() })
        } else if (op=="light") {
            assertEquals(before.cards.map { it.internalId },after.cards.map { it.internalId })
            assertEquals(before.chapterCards,after.chapterCards)
            assertEquals("CARDS_READY",after.builds.single { it.chapterIndex==ch }.state)
            assertTrue(after.slices.any { it.chapterIndex==ch });assertTrue(after.analyses.none { it.chapterIndex==ch })
            assertTrue(after.visualStyles.isNotEmpty())
            after.visualAssets.mapNotNull { it.referenceAssetId }.forEach { id -> assertTrue(after.visualAssets.any { it.id==id }) }
        } else if (op=="rollback") {
            val active=before.cardVersions.filter { it.chapterIndex<ch }.map { it.internalCardId }.toSet()+before.userOverrides.map { it.subjectKey }
            assertEquals(active,after.cards.map { it.internalId }.toSet())
            assertTrue(after.builds.all { it.chapterIndex<ch });assertTrue(after.analyses.all { it.chapterIndex<ch })
            assertTrue(after.directionPlans.all { it.chapterIndex<ch });assertTrue(after.slices.all { it.chapterIndex<ch })
            assertEquals(before.cardVersions.filter { it.chapterIndex<ch }.toSet(),after.cardVersions.toSet())
            after.cards.forEach { c ->
                val latest=after.cardVersions.filter { it.internalCardId==c.internalId }.maxByOrNull { it.chapterIndex }
                assertEquals(latest?.chapterIndex ?: -1,c.currentChapter)
                if (latest==null) {
                    val d=c.cardDocumentJson.cardDoc();assertEquals("手动声音描述",d.voiceDesign)
                    assertTrue(d.summary.text.isEmpty() && d.base.name.refs.isEmpty() && d.chapterPresence.isEmpty())
                    assertEquals(0,c.appearanceCount)
                }
            }
        } else assertEquals(before,after)
        return after
    }
    @Test fun independentDeletesAndFreshImports() = runBlocking {
        val fixtures=AnonymousBook.fixtures()
        val models=fixtures.map { it.model() }
        assertEquals(listOf(20,39,8,28,53),listOf(models.sumOf { it.cards.size },models.sumOf { it.cardVersions.size },
            models.sumOf { it.cardVoices.count { v -> v.voiceMode=="design_local" } },models.sumOf { it.visualAssets.size },models.sumOf { it.storyboardShots.size }))
        val executed=mutableSetOf<String>()
        for ((book,initial) in fixtures.zip(models)) for ((n,op,ch) in book.cases) for (include in listOf(true,false)) {
            val case="Z"+n.toString().padStart(2,'0')
            val media=if (include) "all" else "none"
            val opts=BookZipExportOptions(include,include,include,include)
            val k=book.key
            try {
                val out=CardFirstIntegrationFixture().use { f ->
                    AnonymousBook.seed(f,initial)
                    val data=apply(f,book,case,op,ch)
                    AnonymousBook.export(f,listOf(k),opts).also { zip ->
                        val result=zip.manifest().books.single()
                        assertEquals(data.segments,result.segments);assertEquals(data.cardVersions,result.cardVersions)
                        if (!include) assertTrue(result.mediaSha256.isEmpty())
                        else assertEquals(data.cardVoices.count { it.voiceMode=="design_local" },result.mediaSha256.keys.count { it.startsWith("voices/") })
                        assertEquals(data,f.maintenance.snapshot(k))
                        for (dir in listOf("audio","visual","portraits")) File(f.base,"data/$dir/$k").deleteRecursively()
                    }
                }
                val initialExport=out.manifest().books.single()
                CardFirstIntegrationFixture().use { f ->
                    assertTrue(f.maintenance.snapshot(k).cards.isEmpty())
                    AnonymousBook.install(f,out)
                    val b=f.maintenance.snapshot(k)
                    b.checkRuntime();assertEquals(initialExport.cardVoices,b.cardVoices);assertEquals(initialExport.segmentOverrides,b.segmentOverrides)
                    for (name in initialExport.mediaSha256.keys) assertTrue(File(f.base,BookMedia.path(k,name)).length()>0)
                    replay(f,b)
                    val again=AnonymousBook.export(f,listOf(k),opts).manifest().books.single()
                    assertEquals(initialExport,again)
                    println("MATRIX $case $media PASS $op index=$ch cards=${b.cards.size} versions=${b.cardVersions.size} lines=${b.segments.size} files=${again.mediaSha256.size}")
                    assertTrue(executed.add("$case:$media"))
                }
            } catch (failure:Throwable) { throw AssertionError("$case/$media $op index=$ch",failure) }
        }
        assertEquals(82,executed.size)
    }
}

/** Build the same publication-time proofs from the synthetic book's raw sentences before injecting faults. */
internal fun ExportBookV8.fixtureEvidence(): ExportBookV8 {
    val originals = chapterCards.map { c ->
        val raw = PublicationProof.read(slices.filter { it.analysisId == c.cardBuildId })
        RaCardPublicationEntity(bookKey,c.cardBuildId,c.sourceKey,c.chapterIndex,c.contentHash,ChapterSlicer.VERSION,
            raw.size,PublicationProof.original(raw),if(raw.isEmpty()) PublicationProof.EMPTY else "",c.cardIdsJson,c.tempMapJson,"[]","{}","")
    }
    val checked = analyses.map { a ->
        val raw = PublicationProof.read(slices.filter { it.analysisId == a.id })
        val lines = segments.filter { it.analysisId == a.id }
        val perf = directionLines.filter { it.planId == "line_${a.id}" }
        a.copy(expectedN=raw.size,splitterVersion=ChapterSlicer.VERSION,sliceDigest=PublicationProof.original(raw),
            emptyReason=if(raw.isEmpty()) PublicationProof.EMPTY else "",scriptDigest=PublicationProof.script(a.id,raw,lines,perf),
            presenceJson=RaJsonCodec.encode(SpokenPresence.derive(a,lines)))
    }
    return copy(originals=originals,analyses=checked)
}
