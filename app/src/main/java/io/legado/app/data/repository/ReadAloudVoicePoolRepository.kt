package io.legado.app.data.repository

import android.app.Application
import com.github.jing332.compat.fs.TtsDirProvider
import com.github.jing332.tts.store.TtsConfigStore
import io.legado.app.domain.model.readaloud.VoiceBankRoleType
import io.legado.app.domain.model.readaloud.VoiceGroupInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private fun usableVoice(tag: String, pluginId: String, enabled: Set<String>) =
    tag.isNotBlank() && (pluginId.isBlank() || pluginId in enabled)

/** 只投影当前列表快照，不为徽标重新读盘。与按标签播放一致，首个可用条目占用标签。 */
internal fun effectiveVoiceKeys(
    groups: List<GroupRow>, banks: Set<String>, enabled: Set<String>,
): Pair<String?, Set<String>> {
    val seen = hashSetOf<String>()
    var narrator: String? = null
    var dialog: Set<String> = emptySet()
    for (group in groups) {
        if (group.name !in banks) continue
        val rows = group.entries.filter { row ->
            val tag = row.tag.trim()
            row.enabled && usableVoice(tag, row.pluginId, enabled) && seen.add(tag)
        }
        when (group.roleType) {
            VoiceBankRoleType.NARRATOR -> if (narrator == null && rows.isNotEmpty()) {
                narrator = entryKey(group.groupId, rows.first().id)
            }
            VoiceBankRoleType.DEFAULT_DIALOG -> if (dialog.isEmpty() && rows.isNotEmpty()) {
                // 与 SpeechVoiceResolver 相同：缺任一性别前缀时，该性别可在整池中选。
                val both = listOf("duihuaA", "duihuaB").all { prefix -> rows.any { it.tag.trim().startsWith(prefix) } }
                dialog = rows.filter { !both || VoiceBankRoleType.fromTag(it.tag.trim()) == VoiceBankRoleType.DEFAULT_DIALOG }
                    .mapTo(hashSetOf()) { entryKey(group.groupId, it.id) }
            }
        }
    }
    return narrator to dialog
}

/**
 * 声线池读取（配置列表 → 已选中池）；不存任何朗读分析数据。
 */
class ReadAloudVoicePoolRepository(private val app: Application) {

    suspend fun loadActiveVoiceBanks(): List<String> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(TtsDirProvider.baseDir(app), "_store/readaloud_ext.json")
            if (!file.exists()) return@runCatching emptyList()
            val arr = JSONObject(file.readText().removePrefix("\uFEFF"))
                .optJSONArray("activeVoiceBanks") ?: return@runCatching emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(::add)
                }
            }
        }.getOrDefault(emptyList())
    }

    /** 选择、自动配角、试听与播放都采用配置顺序中首个可用条目。浏览时不序列化整池。 */
    suspend fun loadVoiceTagPool(): List<String> = activeTags { _, _, _ -> Unit }.keys.toList()

    internal suspend fun activeEntry(tag: String): JSONObject? =
        activeTags(tag) { _, entry, _ -> JSONObject(entry.toString()) }[tag]

    suspend fun loadActivePoolTagEntries(): Map<String, Pair<String, String>> =
        activeTags { _, entry, config -> entry.getString("id").trim() to config.toString() }

    suspend fun loadActiveVoiceGroups(): List<VoiceGroupInfo> =
        activeTags { group, _, _ -> group }.entries.groupBy({ it.value }, { it.key }).map { (info, tags) ->
            VoiceGroupInfo(info.optString("name"), info.optString("roleType").trim(), tags)
        }

    private suspend fun <T> activeTags(
        only: String? = null,
        project: (group: JSONObject, entry: JSONObject, config: JSONObject) -> T,
    ): Map<String, T> = withContext(Dispatchers.IO) {
        val banks = loadActiveVoiceBanks().toSet()
        if (banks.isEmpty()) return@withContext emptyMap()
        val plugins = TtsConfigStore.loadPlugins(app)
        val enabled = buildSet {
            for (i in 0 until plugins.length()) {
                val plugin = plugins.optJSONObject(i) ?: continue
                val id = plugin.optString("pluginId").ifBlank { plugin.optString("id") }
                val key = if (plugin.has("isEnabled")) "isEnabled" else "enabled"
                if (id.isNotBlank() && plugin.optBoolean(key, true)) add(id)
            }
        }
        val voices = TtsConfigStore.loadVoices(app)
        val out = LinkedHashMap<String, T>()
        for (g in 0 until voices.length()) {
            val group = voices.optJSONObject(g) ?: continue
            val info = group.optJSONObject("group") ?: continue
            if (info.optString("name") !in banks) continue
            val list = group.optJSONArray("list") ?: continue
            for (i in 0 until list.length()) {
                val entry = list.optJSONObject(i) ?: continue
                if (!entry.optBoolean("isEnabled", true) || entry.isNull("id") || entry.optString("id").isBlank()) continue
                val config = entry.optJSONObject("config") ?: continue
                val tag = config.optJSONObject("speechRule")?.optString("tag").orEmpty().trim()
                if (only != null && only != tag) continue
                if (tag in out) continue
                val pluginId = config.optJSONObject("source")?.optString("pluginId").orEmpty()
                if (!usableVoice(tag, pluginId, enabled)) continue
                out[tag] = project(info, entry, config)
                if (only != null) return@withContext out
            }
        }
        out
    }

    fun expectedVoicePrefix(roletype: String, gender: String, age: String): String =
        io.legado.app.help.readaloud.cardfirst.CardVoiceMapping.tagPrefix(roletype, gender, age)
}
