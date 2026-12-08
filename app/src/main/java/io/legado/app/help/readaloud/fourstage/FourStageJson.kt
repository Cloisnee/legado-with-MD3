package io.legado.app.help.readaloud.fourstage

import org.json.JSONObject

/**
 * 普通 JSON 解码铁律（02 §1）：
 *  - 允许外层空白或至多一层完整 Markdown 围栏；
 *  - 尾随说明/第二个根/截断残片整卷判失败，绝不自动补 `}` 或截取最后一个 `}`；
 *  - 进入 Map/JSONObject 之前先做重复键检测（含 Unicode 转义等价键）。
 */
class JsonShapeException(message: String) : Exception(message)

object FourStageJson {

    data class ScanResult(val duplicatePaths: List<String>)

    /** 流式已闭合槽：raw 保留线上原始片段，重复键必须在 JSONObject 之前用它检测。 */
    data class ClosedSlot(
        val slot: String,
        val body: JSONObject,
        val raw: String,
        /** 该槽后面已经出现下一个章槽键：它是可安全提交的前缀；末槽/单槽必须等正常终态。 */
        val prefix: Boolean,
    )

    fun extract(raw: String): String {
        var text = raw.removePrefix("\uFEFF").trim()
        if (text.startsWith("```")) {
            val firstLineEnd = text.indexOf('\n')
            if (firstLineEnd < 0) throw JsonShapeException("围栏缺内容")
            val fenceLang = text.substring(3, firstLineEnd).trim()
            if (fenceLang.isNotEmpty() && !fenceLang.equals("json", ignoreCase = true)) {
                throw JsonShapeException("不支持的围栏语言：$fenceLang")
            }
            val closing = text.lastIndexOf("```")
            if (closing <= firstLineEnd) throw JsonShapeException("围栏未闭合")
            if (text.substring(closing + 3).isNotBlank()) throw JsonShapeException("围栏外存在尾随内容")
            text = text.substring(firstLineEnd + 1, closing).trim()
        }
        if (text.isEmpty()) throw JsonShapeException("空响应")
        val start = text.indexOfFirst { !it.isWhitespace() }
        if (start < 0 || text[start] != '{') throw JsonShapeException("响应不是 JSON 对象")
        val end = matchingBrace(text, start) ?: throw JsonShapeException("JSON 截断（未闭合）")
        if (text.substring(end + 1).isNotBlank()) throw JsonShapeException("存在尾随说明或第二个 JSON 根")
        return text.substring(start, end + 1)
    }

    fun scan(json: String): ScanResult {
        val duplicates = ArrayList<String>()
        val cursor = Cursor(json, duplicates)
        cursor.parseValue("$")
        cursor.skipWs()
        if (!cursor.eof()) throw JsonShapeException("JSON 根后存在多余内容")
        return ScanResult(duplicates)
    }

    fun decodeObject(raw: String): Pair<String, List<String>> {
        val json = extract(raw)
        val result = scan(json)
        return json to result.duplicatePaths
    }

    private val SLOT_KEY = Regex("^c[0-9]+$")

    /**
     * 流式响应中已完整闭合的章槽对象：只读取 `chapters` 下一层的 `"cN": {...}`。
     * 截断中的末槽返回空；每个完整槽对象携带原始片段，供 token 级重键检测。
     *
     * 只有后面已经出现下一个章槽键的槽才会标记为 prefix；单槽或当前末槽必须等
     * 传输正常终态后由完整解码路径提交，绝不能在 finish_reason=length/坏尾时抢先落库。
     */
    /** 流式已闭合槽扫描结果：重复章槽与槽内重复键都必须在任何前缀提交之前拦下。 */
    data class ClosedSlotsScan(
        val slots: Map<String, ClosedSlot>,
        val duplicateSlots: Set<String> = emptySet(),
        val duplicateKeys: Set<String> = emptySet(),
    )

    fun closedSlots(text: String): Map<String, ClosedSlot> = scanClosedSlots(text).slots

    fun scanClosedSlots(text: String): ClosedSlotsScan {
        val marker = "\"chapters\""
        val keyAt = text.indexOf(marker)
        if (keyAt < 0) return ClosedSlotsScan(emptyMap())
        var i = keyAt + marker.length
        while (i < text.length && text[i] != '{') {
            if (text[i] == '}') return ClosedSlotsScan(emptyMap())
            i++
        }
        if (i >= text.length) return ClosedSlotsScan(emptyMap())
        i++
        val out = LinkedHashMap<String, ClosedSlot>()
        val seenSlots = HashSet<String>()
        val duplicateSlots = LinkedHashSet<String>()
        val duplicateKeys = LinkedHashSet<String>()
        while (i < text.length) {
            while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
            if (i >= text.length || text[i] == '}') break
            if (text[i] != '"') break
            val keyEnd = stringEnd(text, i) ?: break
            val slot = runCatching { JSONObject("{${text.substring(i, keyEnd)}:0}").keys().next() }.getOrNull() ?: break
            i = keyEnd
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length || text[i] != ':') break
            i++
            while (i < text.length && text[i].isWhitespace()) i++
            if (i >= text.length || text[i] != '{') break
            val end = matchingBrace(text, i) ?: break
            if (SLOT_KEY.matches(slot)) {
                if (!seenSlots.add(slot)) duplicateSlots.add(slot)
                val raw = text.substring(i, end + 1)
                runCatching { JSONObject(raw) }.getOrNull()?.let { body ->
                    if (runCatching { scan(raw).duplicatePaths }.getOrDefault(emptyList()).isNotEmpty()) {
                        duplicateKeys.add(slot)
                    }
                    out[slot] = ClosedSlot(slot, body, raw, hasFollowingSlot(text, end + 1, seenSlots, duplicateSlots))
                }
            }
            i = end + 1
        }
        return ClosedSlotsScan(out, duplicateSlots, duplicateKeys)
    }

    /** 闭合槽后是否已有下一个合法章槽键（说明当前槽只是前缀而非末槽）。 */
    private fun hasFollowingSlot(text: String, from: Int, seenSlots: Set<String>, duplicateSlots: MutableSet<String>): Boolean {
        var i = from
        while (i < text.length && (text[i].isWhitespace() || text[i] == ',')) i++
        if (i >= text.length || text[i] != '"') return false
        val keyEnd = stringEnd(text, i) ?: return false
        val nextKey = runCatching { JSONObject("{${text.substring(i, keyEnd)}:0}").keys().next() }.getOrNull()
            ?: return false
        if (nextKey in seenSlots) {
            duplicateSlots.add(nextKey)
            return false
        }
        var afterKey = keyEnd
        while (afterKey < text.length && text[afterKey].isWhitespace()) afterKey++
        return SLOT_KEY.matches(nextKey) && afterKey < text.length && text[afterKey] == ':'
    }

    private fun stringEnd(text: String, start: Int): Int? {
        var escaped = false
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            if (escaped) escaped = false
            else if (c == '\\') escaped = true
            else if (c == '"') return i + 1
            i++
        }
        return null
    }

    private fun matchingBrace(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') inString = false
                continue
            }
            when (c) {
                '"' -> inString = true
                '{', '[' -> depth++
                '}', ']' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return null
    }

    private class Cursor(private val text: String, private val duplicates: MutableList<String>) {
        private var i = 0

        fun eof(): Boolean = i >= text.length

        fun skipWs() {
            while (i < text.length && text[i].isWhitespace()) i++
        }

        fun parseValue(path: String) {
            skipWs()
            if (i >= text.length) throw JsonShapeException("JSON 意外结束")
            when (text[i]) {
                '{' -> parseObject(path)
                '[' -> parseArray(path)
                '"' -> parseString()
                't' -> expect("true")
                'f' -> expect("false")
                'n' -> expect("null")
                else -> parseNumber()
            }
        }

        private fun parseObject(path: String) {
            i++ // {
            skipWs()
            val keys = HashSet<String>()
            if (i < text.length && text[i] == '}') { i++; return }
            while (true) {
                skipWs()
                if (i >= text.length || text[i] != '"') throw JsonShapeException("对象键不是字符串")
                val key = parseString()
                val normalized = unescapeKeyEquivalence(key)
                if (!keys.add(normalized)) duplicates.add("$path.$key")
                skipWs()
                if (i >= text.length || text[i] != ':') throw JsonShapeException("对象键后缺冒号")
                i++
                parseValue("$path.$key")
                skipWs()
                if (i >= text.length) throw JsonShapeException("对象未闭合")
                when (text[i]) {
                    ',' -> { i++; continue }
                    '}' -> { i++; return }
                    else -> throw JsonShapeException("对象分隔符非法")
                }
            }
        }

        private fun parseArray(path: String) {
            i++ // [
            skipWs()
            var index = 0
            if (i < text.length && text[i] == ']') { i++; return }
            while (true) {
                parseValue("$path[$index]")
                index++
                skipWs()
                if (i >= text.length) throw JsonShapeException("数组未闭合")
                when (text[i]) {
                    ',' -> { i++; continue }
                    ']' -> { i++; return }
                    else -> throw JsonShapeException("数组分隔符非法")
                }
            }
        }

        private fun parseString(): String {
            if (i >= text.length || text[i] != '"') throw JsonShapeException("字符串缺引号")
            i++
            val sb = StringBuilder()
            while (i < text.length) {
                val c = text[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= text.length) throw JsonShapeException("字符串转义截断")
                        when (val esc = text[i++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > text.length) throw JsonShapeException("Unicode 转义截断")
                                val hex = text.substring(i, i + 4)
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: throw JsonShapeException("非法 Unicode 转义"))
                                i += 4
                            }
                            else -> throw JsonShapeException("非法转义：\\$esc")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw JsonShapeException("字符串未闭合")
        }

        private fun parseNumber() {
            val start = i
            if (i < text.length && text[i] == '-') i++
            while (i < text.length && text[i].isDigit()) i++
            if (i < text.length && text[i] == '.') {
                i++
                while (i < text.length && text[i].isDigit()) i++
            }
            if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
                i++
                if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
                while (i < text.length && text[i].isDigit()) i++
            }
            if (i == start) throw JsonShapeException("非法 JSON 值")
        }

        private fun expect(word: String) {
            if (!text.startsWith(word, i)) throw JsonShapeException("非法字面量")
            i += word.length
        }
    }

    /** `"1"` 与 `"\u0031"` 视为同一个键。 */
    private fun unescapeKeyEquivalence(key: String): String = key
}
