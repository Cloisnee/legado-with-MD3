package io.legado.app.data.repository

import io.legado.app.data.entities.readaloud.RaChapterSliceEntity
import io.legado.app.data.entities.readaloud.RaDirectionLineEntity
import io.legado.app.data.entities.readaloud.RaSegmentEntity
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.help.readaloud.cardfirst.ChapterSlice
import java.security.MessageDigest
import org.json.JSONArray

/** Typed, length-delimited UTF-8 fields. Offsets remain UTF-16, never normalized. */
internal class PublicationProof(table: String) {
    private val digest = MessageDigest.getInstance("SHA-256")
    init { add("publication-v1", table) }
    fun add(vararg fields: Any?) {
        for (field in fields) {
            val type = when (field) {
                null -> 0
                is String -> 1
                is Int, is Long -> 2
                is Boolean -> 3
                else -> error("不支持的凭据字段")
            }
            digest.update(type.toByte())
            val bytes = (field?.toString() ?: "").toByteArray(Charsets.UTF_8)
            for (n in 3 downTo 0) digest.update((bytes.size ushr (8 * n)).toByte())
            digest.update(bytes)
        }
    }
    fun finish(): String = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    companion object {
        const val EMPTY = "loaded-no-readable-units"
        fun original(rows: List<ChapterSlice>): String {
            val proof = PublicationProof("slices")
            rows.forEachIndexed { i, r ->
                require(r.sliceNo == i + 1 && r.start >= 0 && r.text.isNotBlank() && r.end - r.start == r.text.length) { "原片 ${i + 1} 无效" }
                proof.add(r.sliceNo, r.paragraphIndex, r.fragIndex, r.start, r.end, r.text)
            }
            return proof.finish()
        }
        fun read(rows: List<RaChapterSliceEntity>): List<ChapterSlice> = rows.sortedBy { it.sliceNo }.map {
            ChapterSlice(it.sliceNo, it.paragraphIndex, it.fragIndex, it.start, it.end, it.text)
        }
        fun script(owner: String, slices: List<ChapterSlice>, segments: List<RaSegmentEntity>, lines: List<RaDirectionLineEntity>): String {
            val proof = PublicationProof("script")
            val byId = lines.associateBy { it.segmentId }.toMutableMap()
            require(byId.size == lines.size) { "重复演绎" }
            var cursor = 0
            val plan = "line_$owner"
            for (s in segments.sortedBy { it.sliceNoStart }) {
                val nos = JSONArray(s.sliceNosJson)
                require(s.analysisId == owner && nos.length() > 0 && s.sliceNoStart == cursor + 1 &&
                    s.sliceNoEnd == cursor + nos.length() && s.sliceNoEnd <= slices.size) { "剧本片号断裂：${cursor + 1}" }
                val text = StringBuilder()
                require(s.start == slices[cursor].start) { "段起点不符" }
                repeat(nos.length()) { i ->
                    val part = slices[cursor++]
                    require(nos.get(i) == cursor && part.sliceNo == cursor && part.paragraphIndex == s.paragraphIndex) { "段内片号或段落不符：$cursor" }
                    text.append(part.text)
                }
                require(s.end == slices[cursor - 1].end && text.toString() == s.text) { "片 $cursor 正文或终点不符" }
                val line = byId.remove(s.id)
                when (s.roleType) {
                    SpeechRoleType.Narrator.storageValue -> require(s.characterId == null && line == null) { "旁白归属错误" }
                    SpeechRoleType.Character.storageValue -> if (s.characterId != null) {
                        require(line?.planId == plan) { "片 $cursor 演绎缺失或错版" }
                    } else require(s.surfaceName == "未指定角色" && line == null) { "未指定角色状态不符" }
                    else -> error("片 $cursor 角色类型错误")
                }
                proof.add(s.id, s.analysisId, s.seq, s.chapterPosition, s.sliceNoStart, s.sliceNoEnd, s.text,
                    s.roleType, s.characterId, s.surfaceName, s.source, line?.planId, line?.emotionTag, line?.instruction)
            }
            require(cursor == slices.size && byId.isEmpty()) { "剧本原片覆盖不全：$cursor/${slices.size}，孤立演绎 ${byId.size}" }
            return proof.finish()
        }
    }
}
