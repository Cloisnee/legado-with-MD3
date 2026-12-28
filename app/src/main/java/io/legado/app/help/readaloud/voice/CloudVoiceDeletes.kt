package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.AiModelRepository
import io.legado.app.data.repository.AiProvider
import io.legado.app.data.repository.VoiceSynthPlatforms
import io.legado.app.constant.AppLog
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.drop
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
    internal val clones = CloneVoiceCache(app, db, models, onIdle = { replay() }) { owner, slot, model ->
        record(owner, slot, "", model)
    }
    private val file get() = File(TtsDirProvider.baseDir(app), "_store/pending_cloud_voice_deletes.json")
    private fun load(): List<JSONObject> = if (file.isFile) JSONArray(file.readText()).let { a -> List(a.length()) { a.getJSONObject(it) } } else emptyList()
    private fun save(rows: List<JSONObject>) = VoiceRefAudioProcessor.publish(file, JSONArray(rows).toString().encodeToByteArray())
    private fun JSONObject.matches(owner: String, id: String) = getString("providerId") == owner && optString("cloudVoiceId") == id
    private suspend fun record(owner: String, id: String, op: String?, model: String = "") = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock {
            val rows = load().filterNot {
                (id.isNotBlank() && it.matches(owner,id)) || (op != null && op.isNotBlank() &&
                    it.matches(owner, "") && it.optString("operation") == op)
            }
            save(if (op == null) rows else rows + json("providerId" to owner, "cloudVoiceId" to id, "operation" to op,
                "session" to session, "model" to model, "status" to if (id.isBlank()) "SUBMITTED_UNKNOWN" else "ID_KNOWN"))
        }
    }
    suspend fun pending(owner: String, operation: String): String? = lock.withLock {
        val rows = load()
        val row = rows.find { it.getString("providerId") == owner && it.optString("operation") == operation }
            ?: return@withLock null
        if (row.optString("status") == "DEPLOY_FAILED") throw VoiceFailure("声线部署失败，请手动重新设计")
        if (row.optString("status") == "SUBMITTED_UNKNOWN" || row.optString("cloudVoiceId").isBlank())
            throw VoiceFailure("创建结果未确认，已停止以免重复扣费")
        row.put("session",session)
        save(rows)
        row.optString("cloudVoiceId").takeIf(String::isNotBlank)
    }
    // A crash between create_voice and commit leaves a named operation. A surviving
    // direct binding can resume query_voice. A discarded draft has no future owner.
    private suspend fun reclaim(item: JSONObject, owner: String, id: String): Boolean {
        val operation = item.optString("operation")
        if (operation.isBlank()) return true
        if (item.optString("status") == "SUBMITTED_UNKNOWN" || id.isBlank()) return false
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
                "synthVoiceDesign" !in cfg.invalidVoiceStages &&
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
    // Keep the failed operation blocked across S2 → S3 and restarts, but release
    // its unused ID separately. Manual redesign alone can clear this marker.
    suspend fun retireFailed(owner: String, operation: String, id: String) {
        lock.withLock {
            val rows = load()
            val row = rows.singleOrNull { it.matches(owner, id) && it.optString("operation") == operation } ?: return
            row.put("operation", "").put("status", "DELETE_PENDING")
            save(rows + json("providerId" to owner, "cloudVoiceId" to "", "operation" to operation, "status" to "DEPLOY_FAILED"))
        }
        replay()
    }
    suspend fun markSubmitted(owner: String, operation: String) = record(owner, "", operation)
    suspend fun clearUnaccepted(owner: String, operation: String) = withContext(NonCancellable + Dispatchers.IO) {
        lock.withLock { save(load().filterNot { it.optString("providerId") == owner && it.optString("operation") == operation &&
            it.optString("status") in setOf("SUBMITTED_UNKNOWN", "DEPLOY_FAILED") }) }
    }
    suspend fun remember(owner: String, operation: String, id: String) = record(owner,id,operation)
    private fun previewFile(owner: String, id: String): File {
        val name = io.legado.app.data.repository.RaPlanARepository.digest("$owner:$id")
        return File(app.filesDir, "voice-pending/$name.sample")
    }
    suspend fun savePreview(owner: String, id: String, bytes: ByteArray) = withContext(NonCancellable + Dispatchers.IO) {
        VoiceRefAudioProcessor.publish(previewFile(owner, id), bytes)
    }
    fun preview(owner: String, id: String) = previewFile(owner,id).takeIf { it.isFile }?.readBytes()
    suspend fun ready(owner: String, id: String) = lock.withLock {
        val rows = load()
        rows.firstOrNull { it.matches(owner, id) }?.put("status", "READY")
        save(rows)
    }
    suspend fun complete(owner: String, id: String, published: Boolean) {
        if (published) { record(owner,id,null); previewFile(owner,id).delete() }
        // A failed query/deployment leaves the exact known ID and operation available for recovery.
    }
    suspend fun enqueue(providerId: String, id: String, model: String = "") {
        if (id.isBlank()) return
        try { record(providerId,id,"",model); replay() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { AppLog.putAnalysis("【云端清槽】记录失败，请检查存储空间") }
    }
    fun replay(): Job = scope.launch {
        drain.withLock {
            try {
                clones.sweep()
                val notified = mutableSetOf<String>()
                for (item in lock.withLock { load() }) {
                    val owner = item.getString("providerId")
                    val id = item.optString("cloudVoiceId")
                    if (id.isBlank() || item.optString("status") == "SUBMITTED_UNKNOWN") continue
                    val provider = models.load().providers.find { it.owner == owner && it.enabled } ?: continue
                    if (!reclaim(item,owner,id) || db.characterCardDao.cloudOccupied(owner,id) || clones.occupied(owner,id)) continue
                    val target = VoiceSynthPlatforms.resolve(provider) ?: continue
                    try {
                        if (target.supportsCloudDelete) {
                            val model = item.optString("model").ifBlank {
                                models.load().models.firstOrNull { it.providerId == provider.id }?.modelId.orEmpty()
                            }
                            client.delete(provider, id, model)
                        } else if (notified.add(owner)) {
                            AppLog.putAnalysis("【云端清槽】${target.label} 暂不支持远程删槽，已解除本地绑定，如需释放云端音色请至平台控制台清理")
                        }
                        record(owner,id,null)
                        previewFile(owner,id).delete()
                    }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* Retain the exact owner and retry on the next explicit event. */ }
                }
                val pending = lock.withLock { load() }
                val cleanup = pending.count { it.optString("operation").isBlank() }
                val unknown = pending.count { it.optString("status") == "SUBMITTED_UNKNOWN" }
                if (cleanup > 0) AppLog.putAnalysis("【云端清槽】$cleanup 项待清理，请确认原账号和网络")
                if (unknown > 0) AppLog.putAnalysis("【声音设计】$unknown 项创建结果未确认，已阻止重复创建")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AppLog.putAnalysis("【云端清槽】读取待办失败") }
        }
    }
    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Test results and unrelated model edits must not retry a failed deletion.
            AiModelRepository.changes.drop(1).map { clones.selectedOwner() }.distinctUntilChanged().collect {
                if (clones.hasJournal()) replay().join()
            }
        }
    }
    internal fun close() = scope.cancel()
}
