package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import io.legado.app.constant.AppLog
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal val AiProvider.owner get() = "$id@$voiceEpoch"

/** Local-only journal. Provider ids may be reused, account epochs may not. */
class CloudVoiceDeletes(private val app: Application, private val models: AiModelRepository,
    private val client: VoiceDesignClients, private val db: AppDatabase) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = java.util.UUID.randomUUID().toString()
    private val lock = Mutex()
    private val drain = Mutex()
    private val file get() = File(TtsDirProvider.baseDir(app), "_store/pending_cloud_voice_deletes.json")
    private fun load(): List<JSONObject> = if (file.isFile) JSONArray(file.readText()).let { a -> List(a.length()) { a.getJSONObject(it) } } else emptyList()
    private fun save(rows: List<JSONObject>) = VoiceRefAudioProcessor.publish(file, JSONArray(rows).toString().encodeToByteArray())
    private fun JSONObject.matches(owner: String, id: String) = getString("providerId") == owner && getString("cloudVoiceId") == id
    private suspend fun record(owner: String, id: String, op: String?) = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            val rows = load().filterNot { it.matches(owner,id) }
            save(if (op == null) rows else rows + json("providerId" to owner, "cloudVoiceId" to id, "operation" to op, "session" to session))
        }
    }
    suspend fun pending(owner: String, operation: String): String? = lock.withLock {
        val rows = load()
        val row = rows.find { it.getString("providerId") == owner && it.optString("operation") == operation }
            ?: return@withLock null
        row.put("session",session)
        save(rows)
        row.getString("cloudVoiceId")
    }
    // A crash between create_voice and commit leaves a named operation. A surviving
    // direct binding can resume query_voice. A discarded draft has no future owner.
    private suspend fun reclaim(item: JSONObject, owner: String, id: String): Boolean {
        val operation = item.optString("operation")
        if (operation.isBlank()) return true
        if (item.optString("session") == session) return false
        val dao = db.characterCardDao
        val occupied = dao.cloudOccupied(owner,id)
        val parts = operation.split(':',limit = 4)
        if (!occupied && parts.size == 4) {
            val cfg = models.load()
            val model = cfg.models.find { it.id == cfg.stages.synthVoiceDesign.firstOrNull() }
            val actor = dao.cardByInternalId(parts[1])
            if (actor?.bookKey == parts[0] && actor.status == "ACTIVE" &&
                (dao.voice(parts[1])?.voiceRevision ?: 0).toString() == parts[2] &&
                cfg.stages.synthVoiceClone.isEmpty() && cfg.invalidVoiceStages.isEmpty() &&
                model?.modelId == parts[3] && cfg.providers.any { it.id == model.providerId && it.owner == owner }) return false
        }
        return lock.withLock {
            val rows = load()
            val saved = rows.find { it.matches(owner,id) } ?: return@withLock false
            if (saved.optString("session") == session || saved.optString("operation") != operation) return@withLock false
            if (occupied) save(rows - saved) else {
                saved.put("operation", "")
                save(rows)
            }
            !occupied
        }
    }
    suspend fun remember(owner: String, operation: String, id: String) = record(owner,id,operation)
    suspend fun complete(owner: String, id: String, keep: Boolean) {
        if (keep) record(owner,id,null) else enqueue(owner,id)
    }
    suspend fun enqueue(providerId: String, id: String) {
        if (id.isBlank()) return
        try { record(providerId,id,""); replay() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppLog.putAnalysis("【云端清槽】记录失败，请检查存储空间") }
    }
    fun replay() = scope.launch {
        drain.withLock {
            try {
                for (item in lock.withLock { load() }) {
                    val owner = item.getString("providerId")
                    val id = item.getString("cloudVoiceId")
                    val provider = models.load().providers.find { it.owner == owner && it.enabled } ?: continue
                    if (!reclaim(item,owner,id) || db.characterCardDao.cloudOccupied(owner,id)) continue
                    try { client.delete(provider,id); record(owner,id,null) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Retain the exact owner and retry on the next explicit event. */ }
                }
                val remaining = lock.withLock { load().count { it.optString("operation").isBlank() } }
                if (remaining > 0) AppLog.putAnalysis("【云端清槽】$remaining 项待清理，请确认原账号和网络")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppLog.putAnalysis("【云端清槽】读取待办失败") }
        }
    }
    internal fun close() = scope.cancel()
}
