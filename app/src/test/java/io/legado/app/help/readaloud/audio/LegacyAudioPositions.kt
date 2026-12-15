package io.legado.app.help.readaloud.audio

/** 片段起点 + 片内比例（pos 映射或规则命中位）→ 所在剧本行的句内比例（钳 0..1） */
internal fun AudioPositions.ratioOfUnit(
        segStart: Int,
        segEnd: Int,
        unitStart: Int,
        unitLen: Int,
        hitRatioInUnit: Float,
    ): Float {
        val segLen = (segEnd - segStart).coerceAtLeast(1)
        val base = (unitStart - segStart) +
            hitRatioInUnit.coerceIn(0f, 1f) * unitLen.coerceAtLeast(0)
        return (base / segLen).coerceIn(0f, 1f)
    }
