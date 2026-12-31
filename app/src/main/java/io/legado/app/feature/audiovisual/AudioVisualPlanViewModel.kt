package io.legado.app.feature.audiovisual

import androidx.compose.runtime.Stable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.RaJsonCodec
import io.legado.app.data.repository.RaVisualRepository
import android.net.Uri
import io.legado.app.data.entities.readaloud.RaVisualAssetEntity
import io.legado.app.data.entities.readaloud.RaStoryboardShotEntity
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.help.readaloud.visual.ImageSynthScheduler
import io.legado.app.help.readaloud.visual.PortraitVisualService
import io.legado.app.help.readaloud.visual.StoryboardVisualService
import io.legado.app.help.readaloud.visual.ImageTaskPriority
import io.legado.app.help.readaloud.analysis.queueRefs
import io.legado.app.data.repository.cameraLabel
import io.legado.app.help.readaloud.audio.AudioPlanStore
import io.legado.app.help.readaloud.audio.AudioTagCodec
import io.legado.app.help.readaloud.audio.SoundscapeDirectorService
import io.legado.app.help.readaloud.visual.VisualStyleCard
import io.legado.app.help.readaloud.visual.VisualStyleStore
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

@Stable
internal data class ChapterKey(val book: String, val url: String, val source: String, val index: Int?)

@Stable
internal data class PlanRow(val title: String, val detail: String)

@Stable
internal data class AudioVisualUiState(
    val key: ChapterKey? = null,
    val style: String = "",
    val bookName: String = "",
    val aspect: String = "",
    val locked: Boolean = false,
    val chapters: kotlinx.collections.immutable.ImmutableMap<Int, String> = kotlinx.collections.immutable.persistentMapOf(),
    val cards: ImmutableList<VisualStyleCard> = persistentListOf(),
    val sounds: ImmutableList<PlanRow> = persistentListOf(),
    val shots: ImmutableList<PlanRow> = persistentListOf(),
    val updates: ImmutableList<PlanRow> = persistentListOf(),
    val portraits: ImmutableList<RaVisualRepository.Portrait> = persistentListOf(),
    val assets: ImmutableList<RaVisualAssetEntity> = persistentListOf(),
    val visualShots: ImmutableList<RaStoryboardShotEntity> = persistentListOf(),
    val hasImageModels:Boolean = false,
    val imageTasks:ImmutableList<String> = persistentListOf(),
    val roster: io.legado.app.domain.model.readaloud.archive.ArchiveRoster? = null,
    val filter: io.legado.app.domain.model.readaloud.archive.ArchiveFilterState =
        io.legado.app.domain.model.readaloud.archive.ArchiveFilterState(),
    val portraitTargets: ImmutableList<Int> = persistentListOf(),
    val error: String? = null,
    val previewVersion: Long = 0,
    val deletion: io.legado.app.data.repository.ImageImpact? = null,
)

internal sealed interface PlanIntent {
    data class Expand(val actor: String?) : PlanIntent
    data class Album(val book: String, val index: Int?, val shots: Boolean = true) : PlanIntent
    data class Open(val key: ChapterKey) : PlanIntent
    data class Lock(val id: String?) : PlanIntent
    data class Aspect(val value: String) : PlanIntent
    data class Preview(val card: VisualStyleCard, val uri: Uri? = null) : PlanIntent
    data object DiscardPreview : PlanIntent
    data class Save(val card: VisualStyleCard) : PlanIntent
    data class Restore(val id: String) : PlanIntent
    data class Delete(val id: String) : PlanIntent
    data object FillShots : PlanIntent
    data object RedrawShots : PlanIntent
    data class GeneratePortrait(val cardId: String, val chapter: Int) : PlanIntent
    data class Evolve(val cardId: String, val summary: String, val chapter: Int) : PlanIntent
    data class RegenerateAsset(val id:String,val prompt:String?):PlanIntent
    data class ReplaceAsset(val id:String,val uri:Uri):PlanIntent
    data class DeleteAsset(val id:String):PlanIntent
    data class ConfirmImage(val impact:io.legado.app.data.repository.ImageImpact?):PlanIntent
    data class RegenerateShot(val id:String,val prompt:String?):PlanIntent
    data class ReplaceShot(val id:String,val uri:Uri):PlanIntent
    data class DeleteShot(val id:String):PlanIntent
    data class Rerun(val chapters: Set<Int>) : PlanIntent
}

internal data class StylePreview(val id: String = "", val image: ByteArray? = null, val busy: Boolean = false)

internal class AudioVisualPlanViewModel(
    private val visual: RaVisualRepository,
    private val styles: VisualStyleStore,
    private val director: SoundscapeDirectorService,
    private val models:AiModelRepository,
    private val imageScheduler:ImageSynthScheduler,
    private val portraitsService:PortraitVisualService,
    private val storyboardService:StoryboardVisualService,
    private val cards: io.legado.app.data.repository.CharacterCardRepository,
    private val filters: io.legado.app.domain.model.readaloud.archive.ArchiveFilterStore,
) : ViewModel() {
    private val state = MutableStateFlow(AudioVisualUiState())
    val uiState = state.asStateFlow()
    private val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val effects = messages.asSharedFlow()
    private val draft = MutableStateFlow(StylePreview())
    val preview = draft.asStateFlow()
    private var previewJob: Job? = null
    private var revision = 0L
    private var selection: ChapterKey? = null
    private var reading: Job? = null
    private var albumName = ""
    private var album = false
    private var portraitsOnly = false
    private var readSequence = 0L
    private var opening: Job? = null
    private var owner = 0L
    private var expanded: String? = null
    private var expanding: Job? = null
    private var merging: Job? = null
    private val pending = linkedSetOf<String>()

    private fun leaveSelection() {
        owner++
        readSequence++
        selection = null
        opening?.cancel()
        reading?.cancel()
        merging?.cancel()
        expanding?.cancel()
        expanded = null
        pending.clear()
    }

    /** A hundred progress/ready events for the same asset only need its final DB row. */
    internal fun imageChanged(event: io.legado.app.help.readaloud.visual.ImageTaskEvent) {
        val key = selection?.takeIf { it.book == event.bookKey } ?: return
        val id = event.taskKey.substringAfter("|portrait|", "")
        if (id.isEmpty() && (portraitsOnly || event.chapterIndex != key.index || "|shot|" !in event.taskKey)) return
        pending.add(id)
        if (merging?.isActive == true) return
        val ticket = owner
        merging = viewModelScope.launch {
            try {
                while (pending.isNotEmpty() && ticket == owner) {
                    withContext(Dispatchers.Default) { delay(64) }
                    reading?.join()
                    if (ticket != owner) return@launch
                    val batch = pending.toMutableSet()
                    pending.clear()
                    val frames = if (batch.remove("") && key.index != null)
                        visual.chapterCues(key.book, key.source, key.index).shots.map { it.copy(imagePath = visual.displayImagePath(it.imagePath)) } else null
                    val delta = visual.changedImages(key.book, batch)
                    val count = imageScheduler.taskCount(key.book)
                    if (owner != ticket || state.value.key != key) return@launch
                    val current = state.value
                    val assets = (current.assets.filterNot { it.id in batch } + delta).toImmutableList()
                    val actors = delta.mapTo(hashSetOf()) { it.internalCardId }
                    val bases = assets.filter { it.internalCardId in actors && it.kind == "portrait_base" &&
                        it.status == "READY" && it.filePath.isNotBlank() }.groupBy { it.internalCardId }
                    val people = current.portraits.map { row ->
                        val covers = bases[row.id].orEmpty()
                        val cover = covers.firstOrNull { it.source == "user" } ?: covers.maxByOrNull { it.appearanceVersion }
                        if (cover == null) row else row.copy(path = cover.filePath)
                    }
                    state.value = current.copy(assets = assets, portraits = people.toImmutableList(),
                        updates = appearanceRows(assets, key, people.associate { it.id to it.name }).toImmutableList(),
                        imageTasks = if (count > 0) persistentListOf("$count 张图片正在排队或生成") else persistentListOf(),
                        visualShots = frames?.toImmutableList() ?: current.visualShots)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (ticket == owner) state.update { it.copy(error = e.message ?: "图片刷新失败") } }
        }
    }

    init {
        viewModelScope.launch {
            AudioPlanStore.updates.collect { event ->
                selection?.takeIf { it.book == event.bookKey && it.url == event.bookUrl &&
                    (portraitsOnly || it.index == event.chapterIndex) }?.let(::reload)
            }
        }
        viewModelScope.launch { styles.config.collect { selection?.let(::reload) } }
        viewModelScope.launch { AiModelRepository.changes.collect { selection?.let(::reload) } }
        viewModelScope.launch { imageScheduler.events.collect(::imageChanged) }
    }

    fun onIntent(intent: PlanIntent) {
        if (intent is PlanIntent.Expand) {
            val key = selection ?: return
            expanding?.cancel()
            expanded = intent.actor
            val id = intent.actor ?: return
            val ticket = owner
            expanding = viewModelScope.launch {
                try {
                    val pages = visual.personPages(key.book, id).associateBy { it.id }
                    if (ticket == owner && expanded == id) state.update { ui -> ui.copy(assets = ui.assets.map { old ->
                        pages[old.id]?.takeIf { it.updatedAt >= old.updatedAt } ?: old
                    }.toImmutableList()) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (ticket == owner) state.update { it.copy(error = e.message ?: "图片读取失败") } }
            }
            return
        }
        if (intent is PlanIntent.Album) {
            leaveSelection()
            val ticket = owner
            album = true
            portraitsOnly = !intent.shots
            if (state.value.key?.book != intent.book) state.value = AudioVisualUiState()
            opening = viewModelScope.launch {
                try {
                    val key = requireNotNull(visual.albumKey(intent.book)) { "书籍记录失效，请重新选择" }
                    val selected = if (!intent.shots) intent.index else intent.index ?: visual.albumChapters(intent.book, key.sourceKey).keys.firstOrNull()
                    if (ticket != owner) return@launch
                    albumName = key.selectionLabel
                    val chapter = ChapterKey(intent.book, key.bookUrl, key.sourceKey, selected)
                    selection = chapter
                    reload(chapter)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { if (ticket == owner) state.value = AudioVisualUiState(error = e.message ?: "读取失败") }
            }
            return
        }
        if (intent is PlanIntent.Open) {
            leaveSelection()
            album = false
            portraitsOnly = false
            selection = intent.key
            reload(intent.key)
            return
        }
        val key = selection ?: return
        viewModelScope.launch {
            try {
                when (intent) {
                    is PlanIntent.Lock -> if (intent.id == null) visual.clearUserBookStyleLock(key.book)
                        else visual.setUserBookStyleLock(key.book, intent.id)
                    is PlanIntent.Aspect -> visual.setBookAspect(key.book, intent.value)
                    is PlanIntent.Preview -> preview(intent)
                    PlanIntent.DiscardPreview -> {
                        previewJob?.cancel()
                        draft.value = StylePreview()
                    }
                    is PlanIntent.Save -> {
                        styles.savePreview(intent.card, draft.value.image)
                        revision++
                        draft.value = StylePreview()
                    }
                    is PlanIntent.Restore -> styles.restore(intent.id)
                    is PlanIntent.Delete -> styles.delete(intent.id)
                    is PlanIntent.Rerun -> {
                        val outcomes = intent.chapters.sorted().map { director.rerun(key.url, key.book, key.source, it) }
                        messages.emit(outcomes.groupingBy { it }.eachCount().entries.joinToString("；") { "${it.value}章：${it.key}" })
                    }
                    PlanIntent.FillShots -> generateChapter(key, false)
                    PlanIntent.RedrawShots -> generateChapter(key, true)
                    is PlanIntent.GeneratePortrait -> {
                        require(state.value.key == key && intent.chapter in state.value.portraitTargets) { "请先选择目标章节" }
                        portraitsService.scheduleChapter(key.book, intent.chapter, listOf(intent.cardId),
                            priority = ImageTaskPriority.P0_MANUAL, source = key.source)
                    }
                    is PlanIntent.Evolve -> {
                        require(state.value.key == key && intent.chapter in state.value.portraitTargets) { "请先选择目标章节" }
                        portraitsService.evolveAppearance(key.book, intent.cardId, intent.summary, intent.chapter, key.source)
                    }
                    is PlanIntent.RegenerateAsset -> portraitsService.regenerateAsset(intent.id,intent.prompt,key.source.takeIf { it.isNotBlank() })
                    is PlanIntent.ReplaceAsset -> portraitsService.replaceAssetFromUri(intent.id,intent.uri)
                    is PlanIntent.DeleteAsset -> {
                        val p = portraitsService.removal.preview(key.book,asset=intent.id)
                        if (key==selection) state.value=state.value.copy(deletion=p)
                        return@launch
                    }
                    is PlanIntent.ConfirmImage -> {
                        val p=state.value.deletion ?: return@launch
                        state.value=state.value.copy(deletion=null)
                        if (p!=intent.impact || p.book!=key.book) return@launch
                        messages.emit(portraitsService.removal.confirm(p))
                    }
                    is PlanIntent.RegenerateShot -> storyboardService.regenerateShot(intent.id,intent.prompt)
                    is PlanIntent.ReplaceShot -> storyboardService.replaceShotFromUri(intent.id,intent.uri)
                    is PlanIntent.DeleteShot -> storyboardService.deleteShotFile(intent.id)
                    is PlanIntent.Open, is PlanIntent.Album -> return@launch
                }
                if (key == selection) reload(key)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.emit(e.localizedMessage ?: "更新失败") }
        }
    }

    private fun preview(intent: PlanIntent.Preview) {
        val card = intent.card
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            val prior = draft.value.takeIf { it.id == card.id } ?: StylePreview(card.id)
            draft.value = prior.copy(busy = true)
            try {
                val image = intent.uri?.let { styles.readPreview(it) } ?: generateSample(card)
                draft.value = StylePreview(card.id, image)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                draft.value = prior.copy(busy = false)
                messages.emit(e.message ?: "样图生成失败")
            }
        }
    }

    private suspend fun generateSample(card: VisualStyleCard): ByteArray {
        val slot = listOf("synthStoryboard", "synthPortrait").firstOrNull { models.queueRefs(it).isNotEmpty() }
            ?: error("未配置图像合成模型，请先在模型管理中分配生图模型")
        require(card.artPrompt.isNotBlank()) { "请先填写画风提示词" }
        val key = "_styles|${java.util.UUID.randomUUID()}"
        val result = CompletableDeferred<ByteArray>()
        val request = io.legado.app.help.readaloud.visual.ImageGenRequest(
            "16:9 横幅风景，远山、云层与水岸建筑，近景树枝，水面反射天空，纯空景，无人物无文字。画风要求：${card.artPrompt}",
            card.negativePrompt, "16:9")
        check(imageScheduler.submit(key, "_styles", null, ImageTaskPriority.P0_MANUAL, slot, request,
            onComplete = { output, _ -> result.complete(output.bytes) },
            onFailure = { result.completeExceptionally(IllegalStateException(it)) }))
        imageScheduler.afterFinished(key) { if (!it) result.completeExceptionally(IllegalStateException("样图生成已取消或模型不可用")) }
        return try { result.await() } finally {
            if (!result.isCompleted) withContext(NonCancellable) { imageScheduler.cancelTask(key) }
        }
    }

    private suspend fun generateChapter(key:ChapterKey,redraw:Boolean) {
        val chapter=key.index?:return
        val context=visual.chapterVisualContext(key.book,key.source,chapter)
        val priority=ImageTaskPriority.P0_MANUAL
        storyboardService.scheduleChapterShots(key.book,key.source,chapter,context.characters,context.emotions,priority,redraw)
    }
    private fun reload(key: ChapterKey) {
        val request = ++readSequence
        reading?.cancel()
        reading = viewModelScope.launch {
            try {
                val next=withContext(Dispatchers.IO) { read(key) }
                if (selection != key || request != readSequence) return@launch
                state.value=next.copy(filter=next.roster?.let { filters.get(it.scope) } ?: next.filter,deletion=state.value.deletion.takeIf { state.value.key==key })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (selection == key && request == readSequence) state.value = (state.value.takeIf { it.key == key } ?: AudioVisualUiState(key)).copy(error = e.localizedMessage ?: "读取失败") }
        }
    }

    private fun appearanceRows(assets: List<RaVisualAssetEntity>, key: ChapterKey, names: Map<String, String>) =
        assets.filter { it.effectiveChapter == key.index && it.kind == "portrait_appearance" }
            .map { asset ->
                val status = when (asset.status) {
                    "READY" -> "已就绪"
                    "GENERATING" -> "生成中"
                    "FAILED" -> "生成失败"
                    else -> "待演进"
                }
                PlanRow("${names[asset.internalCardId].orEmpty()} · 外观 v${asset.appearanceVersion} · $status", asset.changeSummary)
            }

    private suspend fun read(key: ChapterKey): AudioVisualUiState {
        val cfg = styles.load()
        val chapter = key.index ?: 0
        val style = visual.effectiveStyleForChapter(key.book, chapter, cfg)
        val chapters = when { portraitsOnly -> visual.archiveLabels(key.url); album -> visual.albumChapters(key.book, key.source); else -> emptyMap() }
        val (portraits, assets) = visual.gallery(key.book, thumbnails = portraitsOnly)
        val roster = if (portraitsOnly) cards.archiveRoster(key.book, key.source) else null
        val filter = roster?.let { filters.get(it.scope) } ?: io.legado.app.domain.model.readaloud.archive.ArchiveFilterState()
        val hasImageModels=models.queueRefs("synthPortrait").isNotEmpty()||models.queueRefs("synthStoryboard").isNotEmpty()
        val tasks=imageScheduler.taskCount(key.book).let{if(it>0) persistentListOf("$it 张图片正在排队或生成") else persistentListOf()}
        val names = portraits.associate { it.id to it.name }
        val targets = if (portraitsOnly) visual.portraitChapters(key.book, key.source) else emptyList()
        val cues = if (portraitsOnly || key.index == null) RaVisualRepository.ScriptCues(emptyList(), emptyList())
            else visual.chapterCues(key.book, key.source, chapter)
        val frames = if (portraitsOnly) emptyList() else cues.shots
        val sounds = cues.audio.map { item ->
            val lane = when (item.type) { AudioTagCodec.TYPE_AMB -> "环境声"; AudioTagCodec.TYPE_BGM -> "BGM"; else -> "音效" }
            PlanRow("$lane · 第 ${item.para} 行 · ${item.displayName} · ${visual.availability(item)}", item.desc)
        }
        val shots = cues.shots.map { shot ->
            val transition = when (shot.transition) { "cut" -> "硬切"; "flash_white" -> "闪白"; else -> "淡入淡出" }
            val present = RaJsonCodec.decode<List<String>>(shot.presentCardIdsJson).mapNotNull(names::get)
            val framing = shot.imagePrompt.substringBefore('】', "").removePrefix("【").replace("·", " · ")
            val cuesHere = cues.audio.filter { it.para in shot.startLine..shot.endLine }
                .joinToString("、") { "行${it.para} ${it.displayName}" }
            PlanRow("镜${shot.shotNo} · ${framing.ifBlank { shot.sceneName }} · ${shot.cameraLabel} · 行${shot.startLine}–${shot.endLine}",
                "${shot.sceneName} · ${shot.aspect} · $transition\n演员：${present.joinToString("、").ifBlank { "无" }}\n" +
                    "${shot.imagePrompt.substringAfter('】')}\n声效：${cuesHere.ifBlank { "无" }}")
        }
        val updates = appearanceRows(assets, key, names)
        return AudioVisualUiState(key, style.card.id, if (album) albumName else "", style.bookAspect,
            style.locked, chapters.toImmutableMap(), cfg.cards.toImmutableList(), sounds.toImmutableList(),
            shots.toImmutableList(), updates.toImmutableList(), portraits.toImmutableList(), assets.toImmutableList(),
            frames.map { it.copy(imagePath=visual.displayImagePath(it.imagePath)) }.toImmutableList(),hasImageModels,tasks,
            previewVersion = revision, roster = roster, filter = filter, portraitTargets = targets.toImmutableList())
    }

    /** 立绘页只提交章节×类型；文本查询只作用于档案页。 */
    fun commitFilter(value: io.legado.app.domain.model.readaloud.archive.ArchiveFilterState) {
        val scope = state.value.roster?.scope ?: return
        filters.put(scope, value)
        state.value = state.value.copy(filter = value)
    }
}
