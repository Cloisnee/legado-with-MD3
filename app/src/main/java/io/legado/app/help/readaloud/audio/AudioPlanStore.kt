package io.legado.app.help.readaloud.audio

import android.content.Context
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.constant.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * B33.4b · AI 导演产出的章节音频计划条目（写剧本 `[[a:…]]` + 驱动播放/预合成）。
 */
data class AudioPlanItem(
    val para: Int,
    val type: String,
    val tag: String = "",
    val desc: String = "",
    val delayMs: Long = 0L,
    /** B34.2：句内触发位置比例（0=句首；AI 前/中/后或规则命中位换算而来） */
    val posRatio: Float = 0f,
    val hold: Int = 0,
    /** BGM 四段关键词：题材/场景/情绪/速度（=素材库文件名「题材-场景-情绪-速度-循环-描述」前四段） */
    val theme: String = "",
    val scene: String = "",
    val mood: String = "",
    val speed: String = "",
    val anchor: String = "",
) {
    /** 展示名：环境/音效用 tag；BGM 用「题材·场景·情绪·速度」（四段词，缺段省略），无字段时回退 tag */
    val displayName: String
        get() = when (type) {
            AudioTagCodec.TYPE_BGM -> listOf(theme, scene, mood, speed)
                .filter { it.isNotBlank() }.joinToString("·").ifBlank { tag }
            else -> tag
        }
}

/** B33.4b · 章节音频计划（source=ai；本地兜底规则层运行时模拟、不写文件） */
data class AudioPlan(
    val source: String = "ai",
    val scriptHash: String = "",
    val ambience: List<AudioPlanItem> = emptyList(),
    val bgm: List<AudioPlanItem> = emptyList(),
    val sfx: List<AudioPlanItem> = emptyList(),
    val analysisId: String = "",
    val directorRevision: Long = 0,
) {
    val itemCount: Int get() = ambience.size + bgm.size + sfx.size
    val isEmpty: Boolean get() = itemCount == 0

    /** 计数文案（唯一条目口径：同轨同名去重——与音频侧「剧本统计」同口径，日志对照用） */
    fun countsText(): String {
        val amb = ambience.distinctBy { it.tag }.size
        val sfxN = sfx.distinctBy { it.tag }.size
        val bgmN = bgm.distinctBy { it.displayName }.size
        return "BGM $bgmN/环境 $amb/音效 $sfxN"
    }
}

/**
 * B33.4b · 章节音频计划存储：`data/books/<书>/audio_plan.<书>.json`，键 = `bookUrl|章号`。
 *
 * - 仅 AI 导演链路写入（source=ai）；失败/未配置/首章非连续 → 无计划（播放侧回退规则层）；
 * - 分析侧无 Context 场景（管线）：由 [remember] 记住应用上下文（与 [AudioLaneScan] 同款口径）。
 */
object AudioPlanStore {
    data class PlanUpdated(val bookKey: String, val bookUrl: String, val chapterIndex: Int, val plan: AudioPlan) {
        fun matches(book: String, url: String?, chapter: Int?, hash: String, revision: Long) =
            bookKey == book && bookUrl == url && chapterIndex == chapter && hash.isNotEmpty() &&
                plan.scriptHash == hash && plan.directorRevision > revision
    }

    private val _updates = MutableSharedFlow<PlanUpdated>(extraBufferCapacity = 16)
    val updates = _updates.asSharedFlow()


    private const val FILE_VERSION = 1
    private val bookLocks = ConcurrentHashMap<String, Mutex>()

    @Volatile
    private var appCtx: Context? = null

    /** 记住应用上下文（引擎/预合成/规则预热时调用） */
    fun remember(context: Context) {
        appCtx = context.applicationContext
    }

    private fun contextOrNull(): Context? =
        appCtx ?: runCatching { splitties.init.appCtx }.getOrNull()

    private val SAFE_KEY = Regex("^[A-Za-z0-9_-]+$")

    private fun file(context: Context, book: String): File {
        require(SAFE_KEY.matches(book)) { "非法 bookKey：$book" }
        return File(TtsDirProvider.baseDir(context), "data/books/$book/audio_plan.json")
    }

    private fun key(bookUrl: String, chapterIndex: Int): String = "$bookUrl|$chapterIndex"

    suspend fun save(book: String, bookUrl: String, chapterIndex: Int, plan: AudioPlan): Boolean =
        saveIfCurrent(book, bookUrl, chapterIndex, plan) { true }

    /** 在同一书级文件锁内重验代次，避免删书/删章后迟到的导演写回计划。 */
    internal suspend fun saveIfCurrent(
        book: String,
        bookUrl: String,
        chapterIndex: Int,
        plan: AudioPlan,
        isCurrent: () -> Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val context = contextOrNull() ?: return@withContext false
        if (book.isBlank() || bookUrl.isBlank() || chapterIndex < 0) return@withContext false
        bookLocks.getOrPut(book) { Mutex() }.withLock {
            if (!isCurrent()) return@withLock false
            runCatching {
                val f = file(context, book)
                f.parentFile?.mkdirs()
                val root = runCatching { read(f) }.getOrElse { JSONObject() }
                root.put("version", FILE_VERSION)
                val plans = root.optJSONObject("plans") ?: JSONObject()
                plans.put(key(bookUrl, chapterIndex), planToJson(plan))
                root.put("plans", plans)
                if (!isCurrent()) return@runCatching false
                write(f, root)
                val update = PlanUpdated(book, bookUrl, chapterIndex, plan)
                if (!_updates.tryEmit(update)) _updates.emit(update)
                true
            }.getOrElse { e ->
                AppLog.putAudioVisual("【视听·规划】音频计划写入失败：${e.localizedMessage}")
                false
            }
        }
    }

    /** 与导演发布使用同一个 Room 写事务队列。只移除指定 URL/章节。 */
    internal suspend fun delete(
        book: String,
        bookUrls: Set<String>,
        chapters: Set<Int>? = null,
        rollbackFrom: Int? = null,
    ) = withContext(Dispatchers.IO) {
        val context = contextOrNull() ?: return@withContext
        if (bookUrls.isEmpty()) return@withContext
        bookLocks.getOrPut(book) { Mutex() }.withLock {
            val f = file(context, book)
            if (!f.isFile) return@withLock
            val root = read(f)
            val plans = root.optJSONObject("plans") ?: return@withLock
            val removed = plans.keys().asSequence().filter { entry ->
                val chapter = entry.substringAfterLast('|').toIntOrNull() ?: return@filter false
                val selected = when {
                    chapters != null && rollbackFrom != null -> chapter in chapters || chapter >= rollbackFrom
                    rollbackFrom != null -> chapter >= rollbackFrom
                    chapters != null -> chapter in chapters
                    else -> true
                }
                entry.substringBeforeLast('|') in bookUrls && selected
            }.toList()
            if (removed.isNotEmpty()) {
                removed.forEach { plans.remove(it) }
                if (plans.length() == 0) {
                    check(f.delete() || !f.exists()) { "删除计划文件失败：${f.path}" }
                    File(f.parentFile, f.name + ".tmp").let { check(!it.exists() || it.delete()) { "删除计划临时文件失败" } }
                    f.parentFile?.takeIf { it.listFiles()?.isEmpty() == true }?.let {
                        check(it.delete() || !it.exists()) { "删除空计划目录失败：${it.path}" }
                    }
                } else write(f, root)
            }
        }
    }

    /** 删书时递归删除 audio_plan.json 与 .tmp；不存在按已清理处理。 */
    internal suspend fun deleteBook(book: String): Boolean = withContext(Dispatchers.IO) {
        val context = contextOrNull() ?: return@withContext true
        bookLocks.getOrPut(book) { Mutex() }.withLock {
            runCatching {
                val dir = file(context, book).parentFile ?: return@runCatching true
                !dir.exists() || dir.deleteRecursively()
            }.getOrDefault(false)
        }
    }

    /** 只核对计划头。整本文件一次读取，绝不按目录逐章反复解码。 */
    internal suspend fun publishedChapters(
        book: String, urls: Set<String>, matches: (Int, String, String, Long) -> Boolean,
    ): List<Int> = withContext(Dispatchers.IO) {
        val context = contextOrNull() ?: return@withContext emptyList()
        val f = file(context, book)
        if (!f.isFile) return@withContext emptyList()
        val plans = read(f).getJSONObject("plans")
        plans.keys().asSequence().mapNotNull { entry ->
            if (entry.substringBeforeLast('|') !in urls) return@mapNotNull null
            val index = entry.substringAfterLast('|').toIntOrNull() ?: return@mapNotNull null
            val plan = plans.getJSONObject(entry)
            index.takeIf { matches(it, plan.optString("analysisId"), plan.optString("scriptHash"), plan.optLong("directorRevision")) }
        }.distinct().sorted().toList()
    }

    suspend fun load(book: String, bookUrl: String, chapterIndex: Int): AudioPlan? =
        withContext(Dispatchers.IO) {
            val context = contextOrNull() ?: return@withContext null
            runCatching {
                val f = file(context, book)
                if (!f.isFile) return@runCatching null
                val root = read(f)
                val plans = root.optJSONObject("plans") ?: return@runCatching null
                plans.optJSONObject(key(bookUrl, chapterIndex))?.let { planFromJson(it) }
            }.getOrNull()
        }

    private fun read(file: File) = JSONObject(file.readText().removePrefix("\uFEFF"))

    private fun write(file: File, root: JSONObject) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.writeText(root.toString())
            if (!tmp.renameTo(file)) tmp.copyTo(file, overwrite = true)
        } finally {
            tmp.delete()
        }
    }

    private fun planToJson(plan: AudioPlan): JSONObject = JSONObject().apply {
        put("scriptHash", plan.scriptHash)
        if (plan.analysisId.isNotEmpty()) put("analysisId", plan.analysisId)
        if (plan.directorRevision > 0) put("directorRevision", plan.directorRevision)
        put("source", plan.source)
        put("updatedAt", System.currentTimeMillis())
        put("lanes", JSONObject().apply {
            put("ambience", itemsToJson(plan.ambience))
            put("bgm", itemsToJson(plan.bgm))
            put("sfx", itemsToJson(plan.sfx))
        })
    }

    private fun itemsToJson(items: List<AudioPlanItem>): JSONArray = JSONArray().apply {
        items.forEach { item ->
            put(JSONObject().apply {
                put("para", item.para)
                if (item.tag.isNotBlank()) put("tag", item.tag)
                if (item.desc.isNotBlank()) put("desc", item.desc)
                if (item.delayMs > 0) put("delayMs", item.delayMs)
                if (item.posRatio > 0f) put("posRatio", item.posRatio.toDouble())
                if (item.hold > 0) put("hold", item.hold)
                if (item.theme.isNotBlank()) put("theme", item.theme)
                if (item.scene.isNotBlank()) put("scene", item.scene)
                if (item.mood.isNotBlank()) put("mood", item.mood)
                if (item.speed.isNotBlank()) put("speed", item.speed)
                if (item.anchor.isNotBlank()) put("anchor", item.anchor)
            })
        }
    }

    private fun planFromJson(o: JSONObject): AudioPlan {
        val lanes = o.optJSONObject("lanes")
        return AudioPlan(
            source = o.optString("source", "ai"),
            scriptHash = o.optString("scriptHash"),
            analysisId = o.optString("analysisId"),
            directorRevision = o.optLong("directorRevision"),
            ambience = itemsFromJson(lanes?.optJSONArray("ambience"), AudioTagCodec.TYPE_AMB),
            bgm = itemsFromJson(lanes?.optJSONArray("bgm"), AudioTagCodec.TYPE_BGM),
            sfx = itemsFromJson(lanes?.optJSONArray("sfx"), AudioTagCodec.TYPE_SFX),
        )
    }

    private fun itemsFromJson(arr: JSONArray?, type: String): List<AudioPlanItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<AudioPlanItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += AudioPlanItem(
                para = o.optInt("para"),
                type = type,
                tag = o.optString("tag"),
                desc = o.optString("desc"),
                delayMs = o.optLong("delayMs"),
                posRatio = o.optDouble("posRatio", 0.0).toFloat(),
                hold = o.optInt("hold"),
                theme = o.optString("theme"),
                scene = o.optString("scene"),
                mood = o.optString("mood"),
                speed = o.optString("speed"),
                anchor = o.optString("anchor"),
            )
        }
        return out
    }
}
