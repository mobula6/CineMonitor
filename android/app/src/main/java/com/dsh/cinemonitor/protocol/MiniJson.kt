package com.dsh.cinemonitor.protocol

/**
 * 极简 JSON 解析/序列化（纯 Kotlin，无 Android 依赖，便于 JVM 单测）。
 *
 * 仅用于 WebSocket 信令 JSON（`hello_request/hello_response/conn_request/conn_response/sdp_offer/
 * sdp_answer/ice_candidate/bye_message`）。解析结果类型：
 * `Map<String, Any?>`（保持键顺序）、`List<Any?>`、`String`、`Long`/`Double`、`Boolean`、`null`。
 */
object MiniJson {

    private class JsonParseException : Exception()

    /** 解析 JSON 文本；任何语法错误返回 null。 */
    fun parse(text: String): Any? {
        val p = Parser(text)
        return try {
            p.skipWs()
            val v = p.parseValue()
            p.skipWs()
            if (p.atEnd()) v else null
        } catch (_: JsonParseException) {
            null
        }
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObjectOrNull(text: String): Map<String, Any?>? = parse(text) as? Map<String, Any?>

    fun serialize(value: Any?): String {
        val sb = StringBuilder()
        write(sb, value)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is String -> writeString(sb, value)
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Float -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is Double -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (v in value) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, v)
                }
                sb.append(']')
            }
            else -> writeString(sb, value.toString())
        }
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') {
                    sb.append("\\u").append(String.format(java.util.Locale.US, "%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= s.length

        fun skipWs() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun fail(): Nothing = throw JsonParseException()

        fun parseValue(): Any? {
            if (i >= s.length) fail()
            return when (s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    if (!s.startsWith("true", i)) fail()
                    i += 4
                    true
                }
                'f' -> {
                    if (!s.startsWith("false", i)) fail()
                    i += 5
                    false
                }
                'n' -> {
                    if (!s.startsWith("null", i)) fail()
                    i += 4
                    null
                }
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            i++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            while (true) {
                skipWs()
                if (i >= s.length || s[i] != '"') fail()
                val key = parseString()
                skipWs()
                if (i >= s.length || s[i] != ':') fail()
                i++
                skipWs()
                map[key] = parseValue()
                skipWs()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return map
                    }
                    else -> fail()
                }
            }
        }

        private fun parseArray(): List<Any?> {
            i++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseValue())
                skipWs()
                if (i >= s.length) fail()
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return list
                    }
                    else -> fail()
                }
            }
        }

        private fun parseString(): String {
            if (i >= s.length || s[i] != '"') fail()
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail()
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) fail()
                                val hex = s.substring(i, i + 4)
                                val code = hex.toIntOrNull(16) ?: fail()
                                sb.append(code.toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            fail()
        }

        private fun parseNumber(): Any {
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var isFloat = false
            if (i >= s.length || s[i] !in '0'..'9') fail()
            while (i < s.length) {
                val c = s[i]
                if (c in '0'..'9') {
                    i++
                } else if (c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-') {
                    isFloat = true
                    i++
                } else {
                    break
                }
            }
            val token = s.substring(start, i)
            if (!isFloat) {
                token.toLongOrNull()?.let { return it }
            }
            return token.toDoubleOrNull() ?: fail()
        }
    }
}
