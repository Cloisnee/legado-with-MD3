package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Account epoch + exact sample bytes. Never persist credentials, text, or audio here. */
internal class CloneVoiceCache(
    private val app: Application, private val db: AppDatabase, private val models: AiModelRepository,
    private val onIdle: () -> Unit,
    private val retire: suspend (String, String, String) -> Unit,
) {
    private val file get() = File(TtsDirProvider.baseDir(app), "_store/clone_voice_cache.json")
    private val refs = VoiceRefAudioProcessor(app)
    private val lock = Mutex()
    private val stripes = Array(32) { Mutex() }
    private val active = mutableMapOf<String, Int>()
    private var sweepPending = false
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun load() = if (file.isFile) JSONArray(file.readText()).let { a ->
        MutableList(a.length()) { a.getJSONObject(it) }
    } else mutableListOf()
    private fun save(rows: List<JSONObject>) = VoiceRefAudioProcessor.publish(file, JSONArray(rows).toString().encodeToByteArray())
    private fun JSONObject.key() = getString("owner") + ":" + getString("sha256")
    fun hasJournal() = file.isFile
    suspend fun selectedOwner(): String? {
        val cfg = models.load()
        val entry = cfg.models.find { it.id == cfg.stages.synthVoiceClone.firstOrNull() } ?: return null
        return cfg.providers.firstOrNull { it.id == entry.providerId && it.voiceTemplate?.enrolls == true }?.owner
    }

    suspend fun <T> use(p: AiProvider, model: String, bytes: ByteArray, register: suspend () -> String,
        synthesize: suspend (String) -> T): T = withContext(Dispatchers.IO) {
        val digest = hash(bytes)
        val key = "${p.owner}:$digest"
        lock.withLock { active[key] = (active[key] ?: 0) + 1 }
        try {
            val id = stripes[key.hashCode() and 31].withLock {
                if (selectedOwner() != p.owner) throw VoiceFailure("声音克隆平台已变更")
                val previous = lock.withLock {
                    val rows = load()
                    val row = rows.singleOrNull { it.key() == key }
                    if (row == null) {
                        // Reserve before upload. A lost POST receipt must never cause a second registration.
                        rows.add(json("owner" to p.owner, "model" to model, "sha256" to digest, "voiceId" to ""))
                        save(rows)
                        null
                    } else row.getString("voiceId").ifBlank { throw VoiceFailure("克隆注册结果未确认，已阻止重复上传") }
                }
                previous ?: try {
                    val slot = register()
                    withContext(NonCancellable) {
                        lock.withLock {
                            val rows = load()
                            rows.single { it.key() == key }.put("voiceId", slot)
                            save(rows)
                        }
                    }
                    slot
                } catch (e: VoiceFailure) {
                    if (e.status in 400..499 && e.status != 408) lock.withLock { save(load().filterNot { it.key() == key }) }
                    throw e
                }
            }
            if (selectedOwner() != p.owner) throw VoiceFailure("声音克隆平台已变更")
            synthesize(id)
        } finally {
            withContext(NonCancellable) {
                val pending = lock.withLock {
                    val remaining = active.getValue(key) - 1
                    if (remaining == 0) active.remove(key) else active[key] = remaining
                    (sweepPending && active.isEmpty()).also { if (it) sweepPending = false }
                }
                if (pending) onIdle()
            }
        }
    }

    suspend fun occupied(owner: String, id: String) = lock.withLock {
        load().any { it.getString("owner") == owner && it.getString("voiceId") == id }
    }

    /** Reconcile after publication, never inside the Room/file rollback transaction. Check all books,
     * including borrowers and portable copies with different filenames but identical sample bytes. */
    suspend fun sweep() = withContext(Dispatchers.IO) {
        if (!file.isFile) return@withContext
        lock.withLock {
            val rows = load()
            if (rows.isEmpty()) return@withLock
            if (active.isNotEmpty()) sweepPending = true
            val owner = selectedOwner()
            val retained = if (owner == null) emptySet() else db.characterCardDao.boundReferenceAudio().distinctBy { it.localRefPath }
                .mapNotNull { row -> refs.file(row.bookKey, row.localRefPath)?.let { hash(it.readBytes()) } }.toSet()
            val stale = rows.filter { row -> row.key() !in active &&
                (row.getString("owner") != owner || row.getString("sha256") !in retained) }
            if (stale.isEmpty()) return@withLock
            val keep = rows - stale.toSet()
            for (row in stale) {
                val account = row.getString("owner")
                val slot = row.getString("voiceId")
                if (slot.isNotBlank() && keep.none { it.getString("owner") == account && it.getString("voiceId") == slot })
                    retire(account, slot, row.getString("model"))
            }
            save(keep)
        }
    }
}
