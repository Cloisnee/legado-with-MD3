package io.legado.app.help.readaloud.analysis

import io.legado.app.help.readaloud.audio.AudioPositions
import io.legado.app.help.readaloud.audio.AudioTagCodec
import org.json.JSONObject

import io.legado.app.help.readaloud.analysis.AudioDirectorContract.THEMES
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.SCENES
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.MOODS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.SPEEDS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.THEME_ALIAS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.SCENE_ALIAS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.MOOD_ALIAS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.SPEED_ALIAS
import io.legado.app.help.readaloud.analysis.AudioDirectorContract.normEnum

/** 退役的段/片段协议只用于历史回归，生产中不再接受此格式。 */
internal object LegacyAudioContractFixture {
    /** 导演条目（段号/片段号定位；后续由管线换算为剧本行锚点+句内比例） */
    data class DirectorItem(
        val para: Int,
        val frag: Int,
        val type: String,
        val tag: String = "",
        val desc: String = "",
        val delayMs: Long = 0L,
        /** 音效片内比例（由 pos 前/中/后 三等分中点映射；非法/缺省=0=片段开头） */
        val posRatio: Float = 0f,
        val hold: Int = 0,
        val theme: String = "",
        val scene: String = "",
        val mood: String = "",
        val speed: String = "",
        val anchor: String = "",
    )

    private const val MAX_SFX = 80
    private const val MAX_AMB = 12
    private const val MAX_BGM = 8

    private val WEIRD_CHARS = Regex("[\\[\\]\\r\\n]")

    /**
     * 校验导演返回。
     * @param unitCounts 段号（1 基）→ 该段片段数（=导演输入内 [m] 总数）
     */
    fun validate(root: JSONObject, unitCounts: Map<Int, Int>): ValidateOutcome<List<DirectorItem>> {
        val items = root.optJSONArray("items")
            ?: return ValidateOutcome(null, "缺少 items 数组（输出格式：{\"items\":[…] }）")
        if (items.length() == 0) {
            return ValidateOutcome(null, "items 为空：未返回任何条目，请按「有动静就标」通读全文后重新输出")
        }
        val errors = ArrayList<String>()
        var bad = 0
        var enumHint = false
        val amb = ArrayList<DirectorItem>()
        val bgm = ArrayList<DirectorItem>()
        val sfx = ArrayList<DirectorItem>()
        val seen = HashSet<String>()
        for (i in 0 until items.length()) {
            val o = items.optJSONObject(i)
            if (o == null) {
                bad++
                continue
            }
            val para = o.optInt("para", -1)
            val type = normType(o.optString("type"))
            if (type == null) {
                bad++
                if (bad <= 5) errors += "第${i + 1}条 type 非法（应为 ambience/bgm/sfx）"
                continue
            }
            val fragCount = unitCounts[para]
            if (fragCount == null || fragCount <= 0) {
                bad++
                if (bad <= 5) errors += "第${i + 1}条 para=$para 不在输入段号内（1..${unitCounts.keys.maxOrNull() ?: 0}）"
                continue
            }
            val fragRaw = o.optInt("frag", 0)
            val frag = when {
                fragRaw <= 0 -> 1
                fragRaw > fragCount -> fragCount
                else -> fragRaw
            }
            val tag = cleanTag(o.optString("tag"))
            val desc = cleanText(o.optString("desc"), 90)
            val anchor = cleanText(o.optString("anchor"), 40)
            val item = when (type) {
                AudioTagCodec.TYPE_AMB -> {
                    if (tag.isBlank()) {
                        bad++
                        if (bad <= 5) errors += "第${i + 1}条环境缺少 tag"
                        null
                    } else {
                        DirectorItem(para, frag, type, tag = tag, desc = desc, anchor = anchor)
                    }
                }

                AudioTagCodec.TYPE_SFX -> {
                    if (tag.isBlank()) {
                        bad++
                        if (bad <= 5) errors += "第${i + 1}条音效缺少 tag"
                        null
                    } else {
                        DirectorItem(
                            para = para,
                            frag = frag,
                            type = type,
                            tag = tag,
                            desc = desc,
                            delayMs = o.optLong("delayMs", 0L).coerceIn(0L, 3000L),
                            posRatio = AudioPositions.ratioOf(o.optString("pos")),
                            anchor = anchor,
                        )
                    }
                }

                else -> {
                    val theme = normEnum(o.optString("theme"), THEMES, THEME_ALIAS)
                    val scene = normEnum(o.optString("scene"), SCENES, SCENE_ALIAS)
                    val mood = normEnum(o.optString("mood"), MOODS, MOOD_ALIAS)
                    val speed = normEnum(o.optString("speed"), SPEEDS, SPEED_ALIAS)
                    if (theme == null || scene == null || mood == null || speed == null) {
                        bad++
                        enumHint = true
                        if (bad <= 5) errors += "第${i + 1}条 BGM 题材/场景/情绪/速度非法" +
                            "（theme=${o.optString("theme")} scene=${o.optString("scene")} " +
                            "mood=${o.optString("mood")} speed=${o.optString("speed")}）"
                        null
                    } else {
                        DirectorItem(
                            para = para,
                            frag = frag,
                            type = type,
                            tag = tag,
                            desc = desc,
                            hold = o.optInt("hold", 15).coerceIn(4, 60),
                            theme = theme,
                            scene = scene,
                            mood = mood,
                            speed = speed,
                            anchor = anchor,
                        )
                    }
                }
            } ?: continue
            val key = "${item.type}|${item.para}|${item.frag}|${item.tag}"
            if (!seen.add(key)) continue
            when (type) {
                AudioTagCodec.TYPE_AMB -> amb += item
                AudioTagCodec.TYPE_BGM -> bgm += item
                else -> sfx += item
            }
        }
        if (amb.isEmpty() && bgm.isEmpty() && sfx.isEmpty()) {
            return ValidateOutcome(null, "全部条目校验失败：" + errors.take(3).joinToString("；") + hintOf(enumHint))
        }
        if (bad >= 3 && bad * 3 >= items.length()) {
            return ValidateOutcome(null, "错误条目过多（$bad/${items.length()}）：" + errors.take(3).joinToString("；") + hintOf(enumHint))
        }
        return ValidateOutcome(
            amb.take(MAX_AMB) + bgm.take(MAX_BGM) + sfx.take(MAX_SFX),
        )
    }

    private fun hintOf(enumHint: Boolean): String = if (!enumHint) "" else
        "。BGM 值集：题材 ${THEMES.joinToString("/")}；场景 ${SCENES.joinToString("/")}；" +
            "情绪 ${MOODS.joinToString("/")}；速度 ${SPEEDS.joinToString("/")}"

    internal fun normType(raw: String): String? {
        return when (raw.trim().lowercase()) {
            "ambience", "amb", "环境", "环境声", "环境音" -> AudioTagCodec.TYPE_AMB
            "sfx", "音效", "effect", "sound" -> AudioTagCodec.TYPE_SFX
            "bgm", "背景音乐", "背景音", "音乐", "music" -> AudioTagCodec.TYPE_BGM
            else -> null
        }
    }

    private fun cleanTag(raw: String): String =
        raw.trim().replace(WEIRD_CHARS, "").trim().take(16)

    private fun cleanText(raw: String, max: Int): String =
        raw.trim().replace(WEIRD_CHARS, "").trim().take(max)
}
