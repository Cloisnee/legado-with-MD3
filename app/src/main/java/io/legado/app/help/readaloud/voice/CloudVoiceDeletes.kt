package io.legado.app.help.readaloud.voice

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import io.legado.app.data.repository.AiModelRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import java.io.File

/** 先记录再异步清槽。队列仅有平台标识和待释放 ID，不序列化任何鉴权资料。 */
class CloudVoiceDeletes(private val app: Application, private val models: AiModelRepository,
    private val client: VoiceDesignClients) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val drain = Mutex()
    private val file get() = File(TtsDirProvider.baseDir(app), "_store/pending_cloud_voice_deletes.json")
    private fun load() = if (file.isFile) JSONArray(file.readText()) else JSONArray()
    private fun save(rows: JSONArray) {
        val dest = file
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".part")
        tmp.writeText(rows.toString())
        check(tmp.renameTo(dest))
    }
    suspend fun enqueue(providerId: String, id: String, platform: String = "") {
        if (id.isBlank()) return
        withContext(NonCancellable + Dispatchers.IO) {
            val kind = platform.ifBlank { models.load().providers.find { it.id == providerId }?.platform.orEmpty() }
            runCatching {
                lock.withLock {
                    val rows = load()
                    if ((0 until rows.length()).none { rows.getJSONObject(it).run {
                            getString("providerId") == providerId && getString("cloudVoiceId") == id } }) {
                        save(rows.put(json("providerId" to providerId, "platform" to kind, "cloudVoiceId" to id,
                            "createdAt" to System.currentTimeMillis())))
                    }
                }
            }.onFailure {
                io.legado.app.constant.AppLog.putAnalysis("【云端清槽】待清理队列写入失败，请检查存储空间")
            }
            replay()
        }
    }
    fun replay() {
        scope.launch {
            if (!drain.tryLock()) return@launch
            try {
                val seen = mutableSetOf<Pair<String,String>>()
                while (isActive) {
                    val item = lock.withLock {
                        val rows = load()
                        (0 until rows.length()).map { rows.getJSONObject(it) }.firstOrNull {
                            seen.add(it.getString("providerId") to it.getString("cloudVoiceId"))
                        }
                    } ?: break
                    val provider = models.load().providers.find { it.id == item.getString("providerId") &&
                        it.kind == "voice_design" && it.platform == item.getString("platform") } ?: continue
                    val id = item.getString("cloudVoiceId")
                    if (runCatching { client.delete(provider, id) }.isSuccess) lock.withLock {
                        val rows = load()
                        for (i in rows.length() - 1 downTo 0) if (rows.getJSONObject(i).run {
                                getString("providerId") == provider.id && getString("cloudVoiceId") == id }) rows.remove(i)
                        save(rows)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { io.legado.app.constant.AppLog.putAnalysis("【云端清槽】读取待清理队列失败") }
            finally { drain.unlock() }
        }
    }
    internal fun close() = scope.cancel()
}
