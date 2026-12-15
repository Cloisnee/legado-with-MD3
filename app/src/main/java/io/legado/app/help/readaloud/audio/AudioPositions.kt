package io.legado.app.help.readaloud.audio

/** 当前剧本行的句内位置与延迟。 */
object AudioPositions {

    const val POS_FRONT = "前"
    const val POS_MID = "中"
    const val POS_BACK = "后"

    /** 前/中/后 → 片内代表性位置比例（三等分中点映射；非法/空白返回 0=片段开头） */
    fun ratioOf(pos: String): Float = when (pos.trim().lowercase()) {
        POS_FRONT, "front", "begin" -> 1f / 6f
        POS_MID, "mid", "middle" -> 0.5f
        POS_BACK, "back", "end" -> 5f / 6f
        else -> 0f
    }

    /** 命中字符位 → 片段内比例（钳 5%~95%） */
    fun ratioOfMatch(matchStart: Int, textLength: Int): Float {
        if (textLength <= 0 || matchStart < 0) return 0f
        return (matchStart.toFloat() / textLength).coerceIn(0.05f, 0.95f)
    }

    /** 延迟估算：比例 × 本句估算时长（毫秒）；比例 ≤0 或空串返回 0（句首） */
    fun delayMs(textLength: Int, ratio: Float, charsPerSec: Float): Long {
        if (textLength <= 0 || ratio <= 0f) return 0L
        val cps = charsPerSec.coerceAtLeast(1f)
        val durMs = textLength * 1000f / cps
        return (durMs * ratio.coerceIn(0f, 0.95f)).toLong().coerceAtLeast(0L)
    }
}