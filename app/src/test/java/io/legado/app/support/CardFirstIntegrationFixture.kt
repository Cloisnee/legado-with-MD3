package io.legado.app.support

import io.legado.app.help.readaloud.voice.*

import android.app.Application
import io.legado.app.data.entities.readaloud.RaCardPublicationEntity
import io.legado.app.data.entities.readaloud.RaChapterBuildEntity
import io.legado.app.data.entities.readaloud.RaCardEntity
import io.legado.app.data.entities.readaloud.RaCardVersionEntity
import io.legado.app.data.entities.readaloud.RaChapterCardsEntity
import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.domain.model.readaloud.cards.CardRef
import io.legado.app.domain.model.readaloud.cards.ChapterPresence
import androidx.test.core.app.ApplicationProvider
import com.github.jing332.compat.fs.TtsDirProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.repository.*
import io.legado.app.domain.gateway.ReadAloudSettingsGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.gateway.DownloadCacheSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.domain.model.settings.DownloadCacheSettings
import io.legado.app.domain.model.settings.OtherSettings
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import io.legado.app.domain.model.settings.ReadAloudSettings
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.help.book.BookHelp
import io.legado.app.help.config.AppConfigStore
import io.legado.app.help.readaloud.analysis.*
import io.legado.app.help.readaloud.audio.*
import io.legado.app.help.readaloud.cardfirst.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import splitties.init.injectAsAppCtx
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** Real Room + actual loopback HTTP. Only remote model responses and ordinary settings are fixtures. */
class CardFirstIntegrationFixture(private val imageClientOverride:io.legado.app.help.readaloud.visual.ImageSynthClient?=null,
    private val fileName: String? = null, queries: ((String) -> Unit)? = null) : AutoCloseable {
    val app: Application = ApplicationProvider.getApplicationContext()
    val base: File = TtsDirProvider.baseDir(app)
    private val storeNames = listOf("clone_voice_cache.json", "pending_cloud_voice_deletes.json", "visual_styles.json", "ai_models.json", "analysis_config.json", "readaloud_ext.json", "voices.json", "plugins.json")
    private val saved = storeNames.associateWith { File(base,"_store/$it").takeIf(File::isFile)?.readBytes() }
    private val savedSpecialWords = File(base, "data/${WordLibraryRepository.SPECIAL_WORDS_FILE}").takeIf(File::isFile)?.readBytes()
    private val savedBareWords = File(base, "data/${WordLibraryRepository.BARE_WORDS_FILE}").takeIf(File::isFile)?.readBytes()
    private val memory = InMemoryAppDatabaseFixture(app,fileName,queries)
    val db = memory.database
    val wordLibrary = WordLibraryRepository(app,db)
    val room = CardFirstRoomFixture(db,wordLibrary)
    val models = AiModelRepository(app)
    val config = AnalysisConfigStore(app)
    val scheduler = AiRequestScheduler()
    val ai = AiSpeechClient(models,scheduler)
    val identities = RaBookIdentityRepository(db,db.raBuildDao,db.bookDao,room.builds)
    val catalog = ReadAloudCatalogRepository(db.bookDao,db.bookChapterDao,db.raBuildDao,room.builds)
    val aloud = AloudSettings()
    val routes = VoiceDesignRouteResolver(aloud, models)
    val refs = VoiceRefAudioProcessor(app)
    val designClients = VoiceDesignClients()
    val cloud = CloudVoiceDeletes(app, models, designClients, db)
    val planA = RaPlanARepository(db,db.raPlanADao)
    val designs = VoiceDesignService(db, room.cards, room.gate, routes, designClients, refs, cloud, VoiceDesignScheduler(), planA, RaCharacterRepository(room.cards))
    val aiVoice = AiVoiceLineSynthesizer(routes, room.cards, refs, VoiceSynthClients(cloud))
    val casting = CardVoiceCasting(ReadAloudVoicePoolRepository(app),room.cards,db,room.gate,designs)
    val styles = io.legado.app.help.readaloud.visual.VisualStyleStore(app)
    val visual = RaVisualRepository(db, styles, app, catalog)
    val imageClients=imageClientOverride?:io.legado.app.help.readaloud.visual.ImageSynthClients()
    val imageScheduler=io.legado.app.help.readaloud.visual.ImageSynthScheduler(models,imageClients)
    val visualStorage=io.legado.app.data.repository.VisualAssetStorage(app)
    val portraitVisual=io.legado.app.help.readaloud.visual.PortraitVisualService(app,db,room.cards,visual,visualStorage,styles,models,imageScheduler,room.gate)
    val storyboardVisual=io.legado.app.help.readaloud.visual.StoryboardVisualService(app,db,visual,visualStorage,models,imageScheduler,portraitVisual,styles)
    val soundscape = SoundscapeDirectorService(db.raDirectionDao,models,ai,config,catalog,room.builds,db,room.gate,visual,styles,storyboardVisual)
    val reading = ReadingSettings()
    val genericClassifier: io.legado.app.domain.gateway.GenericNameClassifier get() = wordLibrary
    val pipeline = newPipeline()
    val textProvider = ChapterTextProvider(db.bookChapterDao,reading)
    val coordinator = ReadAloudBuildCoordinator(pipeline,textProvider,room.builds,identities,db.bookDao,db.bookChapterDao,aloud,config,catalog,room.chapters,soundscape)
    val maintenance = newMaintenance()
    fun newMaintenance() = RaBookMaintenanceRepository(db,room.chapters,db.characterCardDao,db.chapterCardDao,
        db.raBuildDao,db.raDirectionDao,db.raPlanADao,RaPortraitRepository(app),ReadAloudAudioCacheRepository(app),
        db.readAloudAudioDownloadDao,room.gate,coordinator,soundscape,visual,imageScheduler,designs)
    val requests = CopyOnWriteArrayList<JSONObject>()
    private val executor = Executors.newCachedThreadPool { Thread(it,"card-first-http").apply { isDaemon=true } }
    val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
    var response: (JSONObject) -> String = { request -> defaultResponse(request) }
    var status: (JSONObject) -> Int = { 200 }
    var sse = false
    val book = Book(bookUrl="https://card-first.test/book",origin="https://card-first.test/source",name="人物卡测试",author="测试作者",totalChapterNum=30)
    val bookKey: String
    val sourceKey: String get() = book.origin
    init {
        app.injectAsAppCtx();AppConfigStore.init(app);AudioPlanStore.remember(app)
        startKoin { modules(module {
            single<ReadSettingsGateway> { reading }
            single<DownloadCacheSettingsGateway> { CacheSettings() }
            single<OtherSettingsGateway> { MiscSettings() }
        }) }
        io.legado.app.help.config.ReadBookConfig.initialize(
            ReadStyleConfigStore(ReadStyleRepository(HighlightRuleRepository(db.highlightRuleDao, app))), reading,
        )
        if (fileName == null) BookHelp.getChapterContentFile(book, BookChapter(bookUrl = book.bookUrl, url = "chapter-0", index = 0, title = "第1章")).parentFile?.parentFile?.deleteRecursively()
        storeNames.forEach { File(base,"_store/$it").delete() }
        server.executor=executor
        server.createContext("/") { exchange ->
            try {
                val body=JSONObject(exchange.requestBody.bufferedReader().use { it.readText() })
                requests.add(body)
                val code=status(body)
                val content=response(body)
                if(code!=200) reply(exchange,code,content) else {
                    val envelope=JSONObject().put("choices",JSONArray().put(JSONObject().put("message",JSONObject().put("content",content))))
                    if(sse) {
                        val delta=JSONObject().put("choices",JSONArray().put(JSONObject().put("delta",JSONObject().put("content",content))))
                        reply(exchange,200,"data: $delta\n\ndata: [DONE]\n\n","text/event-stream")
                    } else reply(exchange,200,envelope.toString())
                }
            } finally { exchange.close() }
        }
        server.start()
        bookKey = runBlocking {
            if (db.bookDao.getBook(book.bookUrl) == null) db.bookDao.insert(book)
            val key=identities.bookKeyOf(book.bookUrl) ?: requireNotNull(identities.keyOf(book.bookUrl,sourceKey,room.gate.generation()))
            config.save(AnalysisConfigStore.Config())
            configureModels()
            key
        }
    }
    fun newPipeline() = CardFirstPipeline(room.cards,room.chapters,config,models,ai,catalog,casting,planA,room.builds,CardBuildOwners(),genericClassifier)
    suspend fun configureModels(s1:Boolean=true,s2:Boolean=true,s3:Boolean=true,director:Boolean=false) {
        models.save(AiModelsConfig(providers=listOf(AiProvider("fixture","fixture","http://127.0.0.1:${server.address.port}","fixture-key",maxConcurrency=2)),
            models=(1..3).map { AiModelEntry("stage$it","fixture","stage$it","stage$it",requestAttempts=1,validateRetries=1,timeoutMs=10_000) } +
                if (director) listOf(AiModelEntry("director","fixture","director","director",requestAttempts=1,validateRetries=0,timeoutMs=10_000)) else emptyList(),
            stages=AiStageAssignments(stage1=if(s1) listOf("stage1") else emptyList(),stage2=if(s2) listOf("stage2") else emptyList(),stage3=if(s3) listOf("stage3") else emptyList(),audioDirector=if(director) listOf("director") else emptyList())))
    }
    suspend fun enableDesign(url: String, cloudMode: Boolean = false) {
        val cfg = models.load()
        val provider = AiProvider("vd", "设计", if (cloudMode) url.removeSuffix("/v1") + "/api/v1" else url, java.util.UUID.randomUUID().toString(), kind = "voice_design",
            platform = if (cloudMode) "dashscope_vd" else "mimo_vd", maxConcurrency = 2)
        val clone = provider.copy(id = "vc", name = "克隆", kind = "voice_clone", platform = "mimo_vc")
        val design = AiModelEntry("vd", "vd", "设计", if (cloudMode) "cosyvoice-v3.5-plus" else "mimo-v2.5-tts-voicedesign", timeoutMs = 5000)
        check(models.save(cfg.copy(providers = cfg.providers + listOf(provider, clone),
            models = cfg.models + listOf(design, design.copy(id = "vc", providerId = "vc", modelId = "mimo-v2.5-tts-voiceclone")),
            stages = cfg.stages.copy(synthVoiceDesign = listOf("vd"), synthVoiceClone = if (cloudMode) emptyList() else listOf("vc")))))
        aloud.update { it.copy(enableCoreVoiceDesign = true) }
    }
    fun user(request:JSONObject): JSONObject = JSONObject(request.getJSONArray("messages").getJSONObject(1).getString("content").substringBefore("\n\n【上次结构错误】"))
    fun system(request:JSONObject):String = request.getJSONArray("messages").getJSONObject(0).getString("content")
    fun visualResponse(request: JSONObject, allLines: Boolean = false): String {
        val input = user(request)
        val count = input.getInt("lineCount")
        val example = JSONObject(AudioDirectorPrompt.DEFAULT.substringAfter("\n```json\n").substringBefore("\n```"))
        val shots = example.getJSONArray("storyboard")
        val shot = shots.getJSONObject(0).put("endLine", count)
        val audio = shot.getJSONObject("audio")
        val sfx = shots.getJSONObject(1).getJSONObject("audio").getJSONArray("sfx")
        if (allLines) {
            audio.put("sfx", JSONArray((2..count).map { line ->
                JSONObject().put("line", line).put("pos", "中").put("delayMs", 0).put("tag", "动静$line")
                    .put("desc", "顺序验收").put("anchor", "原文锚点$line")
            }))
        } else {
            sfx.getJSONObject(0).put("line", 1)
            audio.put("sfx", sfx)
        }
        example.put("storyboard", JSONArray().put(shot))
        return example.toString()
    }

    fun defaultResponse(request:JSONObject):String {
        val user=user(request)
        return when(request.getString("model")) {
            "stage1" -> if(user.getJSONArray("historyCards").length()>0) """{"revisions":[{"id":"正式编号_1","appearanceEv":[{"kind":"出场","slices":[1],"reason":"林砚在本章开口说话"}]}]}""" else newCardResponse()
            "stage2" -> JSONObject().put("results",JSONArray((0 until user.getJSONArray("groups").length()).map { n ->
                val group=user.getJSONArray("groups").getJSONObject(n)
                val distinct = group.getJSONObject("tempCard").getJSONObject("base").getString("name") == "未来新人"
                JSONObject().put("tempId",group.getString("tempId")).put("decision",if(distinct) "A" else "C")
                    .put("targetId",if(distinct) JSONObject.NULL else group.getJSONArray("candidates").getJSONObject(0).getString("id"))
                    .put("reason",if(distinct) "不同人物" else "同一人物")
            })).toString()
            else -> JSONObject().put("lines",JSONObject().apply { for(n in 1..user.getInt("sliceCount")) put(n.toString(),JSONArray().put(if(user.getJSONArray("cards").length()>0) user.getJSONArray("cards").getJSONObject(0).getString("id") else "旁白").apply {
                if(user.getJSONArray("cards").length()>0) { put("温柔");put("放轻声音") }
            }) }).toString()
        }
    }
    fun newCardResponse(name:String="林砚",doubt:Boolean=false):String {
        fun fact(value:String)=JSONObject().put("value",value).put("reason","原文明确").put("ev",JSONArray())
        return JSONObject().put("newCards",JSONArray().put(JSONObject().put("tempId","临时编号_1")
            .put("appearanceEv",JSONArray().put(JSONObject().put("kind","出场").put("slices",JSONArray().put(1))
                .put("reason","$name 在本章开口发声")))
            .put("base",JSONObject().put("name",fact(name).put("ev",JSONArray().put(1))).put("roleType",fact("核心")).put("gender",fact("男")).put("age",fact("青年")))
            .put("event",JSONObject().put("text","本章出场").put("ev",JSONArray()))
            .put("summary",JSONObject().put("text","人物经历").put("ev",JSONArray()))
            .put("doubts",JSONArray().apply { if(doubt) put(fact("可能改名").put("ev",JSONArray().put(1))) }))).toString()
    }
    /** Give a manually created history card an actual published version and a matching slice.
     * Setting lastChapter alone must never make it into the next S1 window. */
    suspend fun witnessed(chapter: Int, vararg people: RaCardEntity) {
        val text = people.joinToString("与") { it.displayName } + "一同进门。"
        val hash = input(chapter, text).contentHash
        val batch = "cards_${java.util.UUID.randomUUID()}"
        val refs = listOf(CardRef(bookKey, sourceKey, chapter, hash, 1, batch))
        db.chapterCardDao.upsert(RaChapterCardsEntity(batch,bookKey,sourceKey,chapter,hash,batch,
            cardIdsJson = JSONArray(people.map { it.internalId }).toString(), status="CARDS_READY"))
        val cut = RaChapterSliceEntity(batch,bookKey,chapter,1,0,0,0,text.length,text,contentHash=hash,splitterVersion=ChapterSlicer.VERSION)
        db.chapterCardDao.upsertSlices(listOf(cut))
        db.chapterCardDao.insertOriginal(RaCardPublicationEntity(bookKey,batch,sourceKey,chapter,hash,ChapterSlicer.VERSION,1,
            PublicationProof.original(PublicationProof.read(listOf(cut))),"",JSONArray(people.map { it.internalId }).toString(),"{}",RaJsonCodec.encode(PublicationInputs.empty),"{}",""))
        db.raBuildDao.upsertBuild(RaChapterBuildEntity(bookKey,sourceKey,chapter,hash,"CARDS_READY",cardBuildId=batch))
        for (person in people) {
            val head = requireNotNull(room.cards.card(person.internalId))
            val doc = requireNotNull(room.cards.document(head)).copy(chapterPresence = listOf(ChapterPresence("出场","S1",refs,"历史章实证")))
            db.characterCardDao.upsertVersion(RaCardVersionEntity("$batch-${head.cardId}",bookKey,head.internalId,
                head.cardId,chapter,batch,head.displayName,head.roleType,head.gender,head.ageBand,cardDocumentJson=room.cards.encode(doc)))
        }
    }
    fun input(chapter:Int=0,text:String="林砚说道：“你好。”"):ChapterCardInput {
        val paragraphs=listOf(CanonicalSpeechParagraph(0,text,0))
        return ChapterCardInput(book.bookUrl,book.name,bookKey,sourceKey,chapter,"第${chapter+1}章",
            SpeechIdentity.chapterContentHash(paragraphs),paragraphs,"前情🙂甲乙","后续丙丁🙂",room.gate.generation())
    }
    suspend fun cacheChapters(indexes:Iterable<Int>) {
        indexes.forEach { n ->
            val chapter=BookChapter(bookUrl=book.bookUrl,url="chapter-$n",index=n,title="第${n+1}章")
            db.bookChapterDao.insert(chapter);BookHelp.saveText(book,chapter,"林砚说道：“你好。”")
        }
    }
    override fun close() {
        designs.scheduler.close(); cloud.close()
        runBlocking { coordinator.stopSession().forEach { it.join() } }
        soundscape.cancelBook(bookKey)
        storyboardVisual.close()
        runBlocking { imageScheduler.cancelBook(bookKey) }
        imageScheduler.close()
        server.stop(0);executor.shutdownNow();memory.close();stopKoin()
        saved.forEach { (name,bytes) -> File(base,"_store/$name").let { file ->
            if(bytes==null) file.delete() else { file.parentFile?.mkdirs();file.writeBytes(bytes) }
        } }
        if (fileName != null) return
        File(base, "data/${WordLibraryRepository.SPECIAL_WORDS_FILE}").let { file ->
            if (savedSpecialWords == null) file.delete() else { file.parentFile?.mkdirs(); file.writeBytes(savedSpecialWords) }
        }
        File(base, "data/${WordLibraryRepository.BARE_WORDS_FILE}").let { file ->
            if (savedBareWords == null) file.delete() else { file.parentFile?.mkdirs(); file.writeBytes(savedBareWords) }
        }
    }
    class AloudSettings:ReadAloudSettingsGateway {
        private val state=MutableStateFlow(ReadAloudSettings(audioPreDownloadNum=2))
        override val currentSettings get()=state.value
        override val settings=state
        override suspend fun update(transform:(ReadAloudSettings)->ReadAloudSettings) { state.value=transform(state.value) }
    }
    class ReadingSettings:ReadSettingsGateway {
        private val state=MutableStateFlow(ReadSettings())
        override val currentSettings get()=state.value
        override val settings=state
        override suspend fun update(transform:(ReadSettings)->ReadSettings) { state.value=transform(state.value) }
    }
    class CacheSettings:DownloadCacheSettingsGateway {
        private val state=MutableStateFlow(DownloadCacheSettings())
        override val currentSettings get()=state.value
        override val settings=state
        override suspend fun update(transform:(DownloadCacheSettings)->DownloadCacheSettings) { state.value=transform(state.value) }
    }
    class MiscSettings:OtherSettingsGateway {
        private val state=MutableStateFlow(OtherSettings())
        override val currentSettings get()=state.value
        override val settings=state
        override suspend fun update(transform:(OtherSettings)->OtherSettings) { state.value=transform(state.value) }
    }
    private fun reply(exchange:HttpExchange,status:Int,text:String,type:String="application/json") {
        val bytes=text.toByteArray();exchange.responseHeaders.add("Content-Type",type)
        exchange.sendResponseHeaders(status,bytes.size.toLong());exchange.responseBody.use { it.write(bytes) }
    }
}
