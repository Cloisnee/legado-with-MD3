package io.legado.app.help.readaloud.audio

internal object LegacyAudioPrefill {
    private const val MAX_SFX = 80
    private const val MAX_AMB = 12
    private const val MAX_BGM = 8

    /** 兜底计划种子（由管线把 段/片段 锚点换算为剧本行号=segPara + 句内比例） */
    data class PlanSeed(
        val segPara: Int,
        val lane: SynthLane,
        val label: String,
        val ratio: Float = 0f,
    )

    /** 兜底计划：种子 → 章节计划（source=rules；按剧本行号排序；同轨上限） */
    fun buildRulesPlan(seeds: List<PlanSeed>): AudioPlan {
        val amb = ArrayList<AudioPlanItem>()
        val sfx = ArrayList<AudioPlanItem>()
        val bgm = ArrayList<AudioPlanItem>()
        seeds.forEach { seed ->
            if (seed.label.isBlank() || seed.segPara <= 0) return@forEach
            when (seed.lane) {
                SynthLane.AMB -> amb += AudioPlanItem(seed.segPara, AudioTagCodec.TYPE_AMB, tag = seed.label)
                SynthLane.BGM -> bgm += AudioPlanItem(seed.segPara, AudioTagCodec.TYPE_BGM, tag = seed.label)
                else -> sfx += AudioPlanItem(
                    para = seed.segPara,
                    type = AudioTagCodec.TYPE_SFX,
                    tag = seed.label,
                    posRatio = seed.ratio,
                )
            }
        }
        return AudioPlan(
            source = "rules",
            ambience = amb.sortedBy { it.para }.take(MAX_AMB),
            bgm = bgm.sortedBy { it.para }.take(MAX_BGM),
            sfx = sfx.sortedBy { it.para }.take(MAX_SFX),
        )
    }
}
