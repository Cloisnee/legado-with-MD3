package io.legado.app.help.readaloud.audio

import io.legado.app.help.readaloud.analysis.AudioDirectorContract

object AudioPrefill {
    fun laneLabel(lane: SynthLane): String = when (lane) {
        SynthLane.SFX -> "音效"
        SynthLane.AMB -> "环境"
        SynthLane.BGM -> "BGM"
    }

    /** 某片段建议 → 内联标记串（顺序=建议顺序；空白名跳过；BGM 以四段关键词展示） */
    fun markersFor(suggestions: List<AudioLaneScan.Suggestion>): String =
        suggestions.filter { it.label.isNotBlank() }
            .joinToString("") { sug ->
                val shown = if (sug.lane == SynthLane.BGM) {
                    val dims = AudioDirectorContract.dimsOf(sug.label)
                    if (dims.size >= 2) dims.joinToString("·") else sug.label
                } else {
                    sug.label
                }
                "〔${laneLabel(sug.lane)}建议：$shown〕"
            }
}
