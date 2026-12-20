package io.legado.app.help.readaloud.cardfirst

/** 只提取一个闭合对象；严格扫描字符串转义、数字和重复键，绝不补闭合符。 */
class JsonShapeException(message: String) : Exception(message)

object CardJsonShape {

    data class ScanResult(val duplicatePaths: List<String>)

    fun extract(raw: String): String {
        val text = raw.removePrefix("\uFEFF").trim()
        val start = text.indexOf('{')
        if (start < 0) throw JsonShapeException("响应不是 JSON 对象")
        val prefix = text.substring(0, start)
        if ('}' in prefix || prefix.lastIndexOf('[') > prefix.lastIndexOf(']')) {
            throw JsonShapeException("响应不是 JSON 对象")
        }
        val end = matchingBrace(text, start) ?: throw JsonShapeException("JSON 截断（未闭合）")
        val suffix = text.substring(end + 1)
        if ('{' in suffix || '}' in suffix || suffix.trimStart().startsWith(']')) {
            throw JsonShapeException("存在第二个 JSON 根或多余闭合符")
        }
        if ("```" in prefix && "```" !in suffix) throw JsonShapeException("围栏未闭合")
        return text.substring(start, end + 1)
    }

    /** 扫描失败时只允许去掉有效值之后、字符串之外的尾逗号。 */
    private fun cleanTrailingCommas(json: String): String = buildString(json.length) {
        var quoted = false
        var escaped = false
        var prior = ' '
        for ((i, c) in json.withIndex()) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') quoted = false
            } else if (c == '"') quoted = true
            else if (c == ',' && prior !in "[{,:") {
                var j = i + 1
                while (j < json.length && json[j].isWhitespace()) j++
                if (j < json.length && json[j] in "]}") continue
            }
            if (!c.isWhitespace()) prior = c
            append(c)
        }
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
        var json = extract(raw)
        val result = try { scan(json) } catch (e: JsonShapeException) {
            val cleaned = cleanTrailingCommas(json)
            if (cleaned == json) throw e
            json = cleaned
            scan(json)
        }
        return json to result.duplicatePaths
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
                '{' -> depth++
                '}' -> {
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
                if (!keys.add(key)) duplicates.add("$path.$key")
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
                                if (hex.any { it !in "0123456789abcdefABCDEF" }) throw JsonShapeException("非法 Unicode 转义")
                                sb.append(hex.toInt(16).toChar())
                                i += 4
                            }
                            else -> throw JsonShapeException("非法转义：\\$esc")
                        }
                    }
                    in '\u0000'..'\u001f' -> throw JsonShapeException("未转义控制字符")
                    else -> sb.append(c)
                }
            }
            throw JsonShapeException("字符串未闭合")
        }

        private fun parseNumber() {
            fun digits() {
                val start = i
                while (i < text.length && text[i] in '0'..'9') i++
                if (start == i) throw JsonShapeException("非法 JSON 数字")
            }
            if (text.getOrNull(i) == '-') i++
            if (text.getOrNull(i) == '0') i++ else digits()
            if (text.getOrNull(i) == '.') { i++; digits() }
            if (i < text.length && text[i] in "eE") {
                i++
                if (i < text.length && text[i] in "+-") i++
                digits()
            }
        }

        private fun expect(word: String) {
            if (!text.startsWith(word, i)) throw JsonShapeException("非法字面量")
            i += word.length
        }
    }
}
