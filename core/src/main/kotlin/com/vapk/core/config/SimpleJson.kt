package com.vapk.core.config

/**
 * Tiny dependency-free JSON parser for small API responses (ip-api / ipinfo / ipwho.is).
 * Supports objects, arrays, strings (including \\u escapes), numbers, booleans and null.
 */
object SimpleJson {
    fun parseObject(text: String): Map<String, Any?>? = runCatching {
        @Suppress("UNCHECKED_CAST")
        Parser(text).parseValue() as? Map<String, Any?>
    }.getOrNull()

    fun optString(obj: Map<String, Any?>?, key: String): String =
        obj?.get(key)?.toString()?.trim().orEmpty()

    fun optBoolean(obj: Map<String, Any?>?, key: String): Boolean =
        obj?.get(key) == true

    private class Parser(private val text: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWs()
            if (pos >= text.length) return null
            return when (val c = text[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> error("unexpected char '$c' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            pos++ // {
            skipWs()
            if (peek('}')) { pos++; return out }
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                if (!peek(':')) error("expected ':' at $pos")
                pos++
                val value = parseValue()
                out[key] = value
                skipWs()
                when {
                    peek(',') -> pos++
                    peek('}') -> { pos++; return out }
                    else -> error("expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            val out = ArrayList<Any?>()
            pos++ // [
            skipWs()
            if (peek(']')) { pos++; return out }
            while (true) {
                out.add(parseValue())
                skipWs()
                when {
                    peek(',') -> pos++
                    peek(']') -> { pos++; return out }
                    else -> error("expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            if (!peek('"')) error("expected string at $pos")
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) error("bad escape")
                        when (val e = text[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) error("bad unicode escape")
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> error("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            error("unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek('-')) pos++
            while (pos < text.length && text[pos].isDigit()) pos++
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos].isDigit()) pos++
            }
            val raw = text.substring(start, pos)
            return if (isFloat) raw.toDouble() else raw.toLong()
        }

        private fun skipWs() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        private fun peek(c: Char): Boolean = pos < text.length && text[pos] == c

        private fun expect(word: String) {
            if (!text.startsWith(word, pos)) error("expected $word at $pos")
            pos += word.length
        }
    }
}
