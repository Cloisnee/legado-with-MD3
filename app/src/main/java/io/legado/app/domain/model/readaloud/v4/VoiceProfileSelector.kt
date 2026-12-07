package io.legado.app.domain.model.readaloud.v4

import io.legado.app.data.repository.RaJsonCodec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
data class VoiceSliceRangeItem(
    @SerialName("chapter") val chapter: Int,
    @SerialName("contentHash") val contentHash: String = "",
    @SerialName("ranges") val ranges: List<List<Int>> = emptyList(),
)

/**
 * 零反射声线生效区间（04 §B.2）：
 *  - `mode = "slices"`：精确到单句切片号闭区间；
 *  - `mode = "chapters"`：跨章成长/长期伪装区间（`toChapter == -1` 持续至今）。
 */
@Serializable
data class VoiceRangeSpec(
    @SerialName("mode") val mode: String = "slices",
    @SerialName("items") val items: List<VoiceSliceRangeItem> = emptyList(),
    @SerialName("fromChapter") val fromChapter: Int = 0,
    @SerialName("fromSlice") val fromSlice: Int = 1,
    @SerialName("toChapter") val toChapter: Int = -1,
    @SerialName("toSlice") val toSlice: Int = -1,
)

/** 旧段落区间兼容结构（零反射，kotlinx.serialization 直接解码）。 */
@Serializable
private data class LegacyVoiceAnchor(
    @SerialName("chapter") val chapter: Int = 0,
    @SerialName("paragraph") val paragraph: Int = 0,
)

@Serializable
private data class LegacyVoiceRange(
    @SerialName("from") val from: LegacyVoiceAnchor? = null,
    @SerialName("to") val to: LegacyVoiceAnchor? = null,
)

/**
 * 每句台词的 5 级声线方案选择（04 §B.3 纯函数部分；用户单句覆盖由调用方先行处理）。
 *  - 优先锁定非默认方案（窄区间/单句优先，同级重叠冲突回退 DEFAULT）；
 *  - 其次未锁定的非默认方案（DISGUISE > BODY > AGE_PERIOD > CUSTOM，窄区间优先）；
 *  - 最终回落本人的 DEFAULT 方案。
 */
object VoiceProfileSelector {

    private data class Match(
        val profile: RaVoiceProfile,
        /** 越小越精确：切片级 = 覆盖切片数；章节级/段落级 = Int.MAX_VALUE。 */
        val spanWidth: Int,
    )

    fun select(
        profiles: List<RaVoiceProfile>,
        chapterIndex: Int,
        paragraphIndex: Int,
        sliceNo: Int = 0,
        contentHash: String = "",
    ): RaVoiceProfile? {
        if (profiles.isEmpty()) return null
        val defaultProfile = profiles.firstOrNull { it.kind == RaVoiceProfileKind.DEFAULT }
            ?: profiles.firstOrNull()
        val matched = profiles
            .filter { it.kind != RaVoiceProfileKind.DEFAULT }
            .mapNotNull { profile ->
                matchWidth(profile.rangeJson, chapterIndex, paragraphIndex, sliceNo, contentHash)
                    ?.let { width -> Match(profile, width) }
            }
        if (matched.isEmpty()) return defaultProfile

        val locked = matched.filter { it.profile.locked }
        if (locked.isNotEmpty()) {
            return resolveBestOrConflict(locked, defaultProfile)
        }
        return resolveBestOrConflict(matched, defaultProfile)
    }

    private fun resolveBestOrConflict(
        candidates: List<Match>,
        defaultProfile: RaVoiceProfile?,
    ): RaVoiceProfile? {
        if (candidates.size == 1) return candidates.first().profile
        val sorted = candidates.sortedWith(
            compareBy<Match> { it.spanWidth }
                .thenByDescending { RaVoiceProfileKind.priorityOf(it.profile.kind) },
        )
        val first = sorted[0]
        val second = sorted[1]
        // 同级重叠冲突（相同精确度且相同类型优先级）：回退本音，不随机抖动（04 §B.3）。
        if (first.spanWidth == second.spanWidth &&
            RaVoiceProfileKind.priorityOf(first.profile.kind) == RaVoiceProfileKind.priorityOf(second.profile.kind)
        ) {
            return defaultProfile
        }
        return first.profile
    }

    fun rangeContains(
        rangeJson: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        sliceNo: Int = 0,
        contentHash: String = "",
    ): Boolean = matchWidth(rangeJson, chapterIndex, paragraphIndex, sliceNo, contentHash) != null

    private fun matchWidth(
        rangeJson: String,
        chapterIndex: Int,
        paragraphIndex: Int,
        sliceNo: Int,
        contentHash: String,
    ): Int? {
        if (rangeJson.isBlank()) return null
        return runCatching {
            val trimmed = rangeJson.trim()
            if (!trimmed.startsWith("{")) return@runCatching null
            val root = RaJsonCodec.json.parseToJsonElement(trimmed).jsonObject
            when (root["mode"]?.jsonPrimitive?.contentOrNull ?: "") {
                "slices" -> {
                    if (sliceNo <= 0) return@runCatching null
                    val spec = RaJsonCodec.decode<VoiceRangeSpec>(trimmed)
                    var best: Int? = null
                    for (item in spec.items) {
                        if (item.chapter != chapterIndex) continue
                        if (contentHash.isNotBlank() && item.contentHash.isNotBlank() &&
                            item.contentHash != contentHash
                        ) continue
                        for (pair in item.ranges) {
                            if (pair.size < 2) continue
                            val start = pair[0]
                            val end = pair[1]
                            if (sliceNo in start..end) {
                                val width = (end - start + 1).coerceAtLeast(1)
                                if (best == null || width < best) best = width
                            }
                        }
                    }
                    best
                }
                "chapters" -> {
                    val spec = RaJsonCodec.decode<VoiceRangeSpec>(trimmed)
                    val effSlice = if (sliceNo > 0) sliceNo else 1
                    val afterStart = chapterIndex > spec.fromChapter ||
                        (chapterIndex == spec.fromChapter && effSlice >= spec.fromSlice)
                    val beforeEnd = spec.toChapter < 0 || chapterIndex < spec.toChapter ||
                        (chapterIndex == spec.toChapter && (spec.toSlice < 0 || effSlice <= spec.toSlice))
                    if (afterStart && beforeEnd) Int.MAX_VALUE else null
                }
                else -> {
                    // 兼容既有段落区间 JSON {"from":{"chapter":..,"paragraph":..},"to":{...}}（零反射）。
                    val spec = RaJsonCodec.decode<LegacyVoiceRange>(trimmed)
                    val from = spec.from ?: return@runCatching null
                    val to = spec.to
                    val afterStart = chapterIndex > from.chapter ||
                        (chapterIndex == from.chapter && paragraphIndex >= from.paragraph)
                    val beforeEnd = to == null || to.chapter < 0 || chapterIndex < to.chapter ||
                        (chapterIndex == to.chapter && (to.paragraph < 0 || paragraphIndex <= to.paragraph))
                    if (afterStart && beforeEnd) Int.MAX_VALUE else null
                }
            }
        }.getOrNull()
    }

    /**
     * 档案页「生效区间」文本解析：`1-3`（连续章节）/ `5`（单章）/ `3-`（自第 3 章起）；空串=全书。
     * 返回 chapters 模式的 rangeJson；格式非法返回 null（界面明确报错，不静默当全书）。
     */
    fun parseChapterRange(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val match = Regex("^(\\d+)(?:\\s*-\\s*(\\d+)?)?$").matchEntire(trimmed) ?: return null
        val startChapter = match.groupValues[1].toIntOrNull() ?: return null
        if (startChapter < 1) return null
        val hasDash = match.value.contains('-')
        val endText = match.groupValues[2]
        val endChapter = when {
            !hasDash -> startChapter
            endText.isBlank() -> -1
            else -> endText.toIntOrNull() ?: return null
        }
        if (endChapter > 0 && endChapter < startChapter) return null
        return RaJsonCodec.encode(
            VoiceRangeSpec(
                mode = "chapters",
                fromChapter = startChapter - 1,
                toChapter = if (endChapter < 0) -1 else endChapter - 1,
            ),
        )
    }

    fun encodeSliceRange(
        chapterIndex: Int,
        contentHash: String,
        ranges: List<IntRange>,
    ): String {        val normalized = normalizeRanges(ranges)
        return RaJsonCodec.encode(
            VoiceRangeSpec(
                mode = "slices",
                items = listOf(VoiceSliceRangeItem(chapterIndex, contentHash, normalized)),
            ),
        )
    }

    fun appendSliceRange(
        existingRangeJson: String,
        chapterIndex: Int,
        contentHash: String,
        ranges: List<IntRange>,
    ): String {
        val current = runCatching {
            if (existingRangeJson.contains("\"mode\"") && existingRangeJson.contains("\"slices\"")) {
                RaJsonCodec.decode<VoiceRangeSpec>(existingRangeJson)
            } else null
        }.getOrNull() ?: return encodeSliceRange(chapterIndex, contentHash, ranges)
        val mergedItems = current.items.filterNot {
            it.chapter == chapterIndex && (contentHash.isBlank() || it.contentHash == contentHash)
        } + VoiceSliceRangeItem(
            chapter = chapterIndex,
            contentHash = contentHash,
            ranges = normalizeRanges(
                current.items.filter { it.chapter == chapterIndex && (contentHash.isBlank() || it.contentHash == contentHash) }
                    .flatMap { it.ranges }
                    .mapNotNull { if (it.size >= 2) it[0]..it[1] else null } + ranges,
            ),
        )
        return RaJsonCodec.encode(current.copy(items = mergedItems.sortedBy { it.chapter }))
    }

    private fun normalizeRanges(ranges: List<IntRange>): List<List<Int>> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.filter { it.first > 0 && it.last >= it.first }.sortedBy { it.first }
        if (sorted.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>()
        for (r in sorted) {
            val prev = out.lastOrNull()
            if (prev != null && r.first <= prev.last + 1) {
                out[out.lastIndex] = prev.first..maxOf(prev.last, r.last)
            } else {
                out.add(r)
            }
        }
        return out.map { listOf(it.first, it.last) }
    }
}
