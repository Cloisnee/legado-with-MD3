package io.legado.app.data.repository

import org.json.JSONArray
import org.json.JSONObject

internal enum class VoiceLevel { PLUGIN, POOL, CATEGORY, ENTRY }
internal data class VoiceParent(val level: VoiceLevel, val pool: Long = 0, val path: String = "")
internal data class VoiceOrder(val parent: VoiceParent, val before: List<String>, val after: List<String>) {
    init {
        require(before.size == after.size && before.toSet().size == before.size && before.toSet() == after.toSet())
    }
}

/** Drop on a sibling, never into it. Preserve source order even for a backwards drag. */
internal fun List<String>.moveBlock(from: String, to: String, selection: Set<String>): List<String> {
    if (from == to) return this
    val block = if (from in selection) selection else setOf(from)
    if (to in block) return this
    val start = indexOf(from)
    val end = indexOf(to)
    if (start < 0 || end < 0) return this
    val (moving, rest) = partition { it in block }
    if (moving.size != block.size) return this
    return rest.toMutableList().apply { addAll(indexOf(to) + if (end > start) 1 else 0, moving) }
}

/** The file identity remains the original string. Avoid Android optLong's lossy Double conversion. */
private fun stableVoiceId(value: String) = java.util.UUID.nameUUIDFromBytes(value.toByteArray()).mostSignificantBits or Long.MIN_VALUE
internal fun JSONObject.localVoiceId(): Long {
    if (isNull("id")) return 0L
    val raw = getString("id")
    if (raw.isBlank()) return 0L
    return raw.toLongOrNull()?.takeIf { it.toString() == raw } ?: stableVoiceId("id:$raw")
}

internal fun entryKey(pool: Long, id: Long) = "g${pool}_e$id"
private fun categoryKey(pool: Long, path: String) = "c$pool|$path"
internal val pluginParent = VoiceParent(VoiceLevel.PLUGIN)
private val poolParent = VoiceParent(VoiceLevel.POOL)

/** Headers are selected explicitly. Selecting every leaf never promotes them to a group. */
internal data class VoiceSelection(val leaves: Set<String> = emptySet(), val headers: Set<String> = emptySet())

internal class VoiceTree(groups: List<GroupRow>) {
    val pools = groups.associateBy { "p${it.groupId}" }
    val categories = mutableMapOf<String, String>()
    val entries = linkedMapOf<String, EntryRow>()
    val parent = mutableMapOf<String, VoiceParent>()
    val members = mutableMapOf<String, Set<String>>()
    val siblings = mutableMapOf<VoiceParent, List<String>>()

    init {
        siblings[poolParent] = pools.keys.toList()
        for ((key, group) in pools) {
            val id = group.groupId
            parent[key] = poolParent
            val catParent = VoiceParent(VoiceLevel.CATEGORY, id)
            val cats = mutableListOf<String>()
            val all = linkedSetOf<String>()
            for ((path, rows) in group.entries.groupBy { it.categoryPath.trim() }) {
                val owner = VoiceParent(VoiceLevel.ENTRY, id, path)
                val keys = linkedSetOf<String>()
                for (row in rows) {
                    val leaf = entryKey(id, row.id)
                    entries[leaf] = row
                    parent[leaf] = owner
                    keys.add(leaf)
                }
                all.addAll(keys)
                siblings[owner] = keys.toList()
                if (path.isNotEmpty()) {
                    val cat = categoryKey(id, path)
                    cats.add(cat)
                    categories[cat] = path
                    parent[cat] = catParent
                    members[cat] = keys
                }
            }
            siblings[catParent] = cats
            members[key] = all
        }
    }

    fun visible(expanded: Set<String>, preview: VoiceOrder?): List<String> = buildList {
        fun keys(owner: VoiceParent) = if (owner == preview?.parent) preview.after else siblings[owner].orEmpty()
        for (pool in keys(poolParent)) {
            add(pool)
            if (pool !in expanded) continue
            val id = pools.getValue(pool).groupId
            addAll(keys(VoiceParent(VoiceLevel.ENTRY, id)))
            for (cat in keys(VoiceParent(VoiceLevel.CATEGORY, id))) {
                add(cat)
                if (cat in expanded) addAll(keys(VoiceParent(VoiceLevel.ENTRY, id, categories.getValue(cat))))
            }
        }
    }

    fun ids(key: String): Set<String> = members[key] ?: if (key in entries) setOf(key) else emptySet()

    fun select(previous: VoiceSelection, key: String, leaves: Set<String>): VoiceSelection {
        val kept = previous.headers.filterTo(linkedSetOf()) { h ->
            members[h]?.let { it.isNotEmpty() && leaves.containsAll(it) } == true
        }
        val block = members[key]
        if (!block.isNullOrEmpty() && leaves.containsAll(block)) {
            kept.removeAll { h -> members.getValue(h).any(block::contains) }
            kept.add(key)
        }
        return VoiceSelection(leaves, kept)
    }

    fun roots(selection: VoiceSelection): Set<String> {
        if (selection.headers.isEmpty()) return selection.leaves
        val rest = selection.leaves.toMutableSet()
        for (key in selection.headers) members[key]?.forEach { rest.remove(it) }
        return rest + selection.headers
    }

    fun drag(from: String, to: String, roots: Set<String>, preview: VoiceOrder?): VoiceOrder? {
        val owner = parent[from] ?: return null
        if (parent[to] != owner || (from in roots && roots.any { parent[it] != owner })) return null
        val original = siblings.getValue(owner)
        val current = if (owner == preview?.parent) preview.after else original
        val next = current.moveBlock(from, to, roots)
        return if (next == current) null else VoiceOrder(owner, original, next)
    }

    fun edge(roots: Set<String>, top: Boolean): List<VoiceOrder> = roots.mapNotNull { parent[it] }.distinct().mapNotNull { owner ->
        val original = siblings.getValue(owner)
        val (picked, rest) = original.partition { it in roots }
        val next = if (top) picked + rest else rest + picked
        if (next == original) null else VoiceOrder(owner, original, next)
    }
}

/** Reorder original JSON objects in their own slots. Unknown records never disappear. */
internal object VoiceOrderJson {
    private fun JSONObject.path() = optString("categoryPath").trim()
    private fun JSONObject.visible() = optJSONObject("config")?.optJSONObject("speechRule") != null
    private fun JSONArray.indices() = 0 until length()
    private fun JSONArray.pool(id: Long) = getJSONObject(indices().single {
        optJSONObject(it)?.optJSONObject("group")?.localVoiceId() == id
    })

    /** Allocate missing ids once on import; do not guess which of two existing ids wins. */
    fun checkImport(raw: JSONArray) {
        val used = hashSetOf<Long>()
        fun assign(o: JSONObject, seen: MutableSet<Long>, fallback: () -> String) {
            if (o.localVoiceId() == 0L) o.put("id", stableVoiceId(fallback()))
            require(seen.add(o.localVoiceId())) { "同一层出现重复 ID，未覆盖原配置" }
        }
        for (i in raw.indices()) {
            val group = raw.getJSONObject(i)
            val meta = group.getJSONObject("group")
            assign(meta, used) { "pool:" + meta.getString("name").trim().also { require(it.isNotEmpty()) } }
            val list = group.getJSONArray("list")
            val seen = hashSetOf<Long>()
            for (j in list.indices()) {
                val e = list.getJSONObject(j)
                assign(e, seen) {
                    val config = e.optJSONObject("config")
                    val rule = config?.optJSONObject("speechRule")
                    val source = config?.optJSONObject("source")
                    val identity = listOf(rule?.optString("tagRuleId"), rule?.optString("tag"),
                        source?.optString("pluginId"), source?.optString("locale"), source?.optString("voice"))
                    val key = if (identity.all { it.isNullOrBlank() }) e.toString() else JSONArray(identity).toString()
                    "entry:${meta.getString("id")}:$key"
                }
                e.put("groupId", meta.get("id"))
            }
        }
    }

    fun apply(raw: JSONArray, orders: List<VoiceOrder>) {
        val grouped = orders.groupBy { it.parent.pool }
        for ((pool, patches) in grouped) {
            val target = if (pool == 0L) raw else raw.pool(pool).getJSONArray("list")
            val changes = patches.associateBy { it.parent }
            val slots = mutableMapOf<VoiceParent, MutableList<Int>>()
            val blocks = mutableMapOf<VoiceParent, LinkedHashMap<String, MutableList<JSONObject>>>()
            val first = patches.first().parent
            for (i in target.indices()) {
                val row = target.optJSONObject(i) ?: continue
                val owner = when (first.level) {
                    VoiceLevel.ENTRY -> VoiceParent(VoiceLevel.ENTRY, pool, row.path())
                    else -> first
                }
                if (owner !in changes) continue
                val key = when (owner.level) {
                    VoiceLevel.PLUGIN -> row.optString("pluginId").ifBlank { row.optString("id") }.takeIf { it.isNotBlank() } ?: continue
                    VoiceLevel.POOL -> "p${row.optJSONObject("group")?.localVoiceId() ?: continue}"
                    VoiceLevel.CATEGORY -> if (row.visible() && row.path().isNotEmpty()) categoryKey(pool, row.path()) else continue
                    VoiceLevel.ENTRY -> if (row.visible()) entryKey(pool, row.localVoiceId()) else continue
                }
                slots.getOrPut(owner) { mutableListOf() }.add(i)
                val block = blocks.getOrPut(owner) { linkedMapOf() }.getOrPut(key) { mutableListOf() }
                require(block.isEmpty() || owner.level == VoiceLevel.CATEGORY)
                block.add(row)
            }
            for (change in patches) {
                val owner = change.parent
                val old = blocks.getValue(owner)
                require(old.keys.toList() == change.before) { "配置已变更，请刷新重试" }
                val positions = slots.getValue(owner).iterator()
                for (key in change.after) for (obj in old.getValue(key)) {
                    val i = positions.next()
                    when (owner.level) {
                        VoiceLevel.POOL -> obj.getJSONObject("group").put("order", i)
                        VoiceLevel.PLUGIN -> obj.put("order", i)
                        else -> Unit
                    }
                    target.put(i, obj)
                }
            }
        }
    }

    fun rename(raw: JSONArray, id: Long, previous: String, next: String, category: Boolean) {
        require(next.isNotBlank() && id != 0L)
        val group = raw.pool(id)
        if (!category) {
            require(group.getJSONObject("group").optString("name") == previous)
            require(raw.indices().none { raw.optJSONObject(it)?.optJSONObject("group")?.optString("name")?.trim() == next })
            group.getJSONObject("group").put("name", next)
        } else {
            val entries = group.getJSONArray("list")
            val rows = entries.indices().mapNotNull { entries.optJSONObject(it) }
            require(previous.isNotBlank() && rows.none { it.path() == next })
            val matches = rows.filter { it.path() == previous }
            require(matches.isNotEmpty())
            matches.forEach { it.put("categoryPath", next) }
        }
    }
}
