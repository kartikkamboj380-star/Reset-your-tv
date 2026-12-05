package com.tvresetbridge.core.json

/**
 * Zero-dependency, low-allocation RFC 8259 JSON parser and serializer designed
 * for 512 MB RAM Android TV targets and pure JVM unit testing.
 */
class JsonException(message: String) : IllegalArgumentException(message)

class JsonObj(private val map: LinkedHashMap<String, Any?> = LinkedHashMap()) {
    fun put(key: String, value: Any?): JsonObj {
        map[key] = value
        return this
    }

    fun has(key: String): Boolean = map.containsKey(key) && map[key] != null

    fun optString(key: String, default: String = ""): String {
        val v = map[key] ?: return default
        return v.toString()
    }

    fun optNullableString(key: String): String? {
        val v = map[key] ?: return null
        return v.toString()
    }

    fun optInt(key: String, default: Int = 0): Int {
        val v = map[key] ?: return default
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }
    }

    fun optNullableInt(key: String): Int? {
        val v = map[key] ?: return null
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
    }

    fun optLong(key: String, default: Long = 0L): Long {
        val v = map[key] ?: return default
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }
    }

    fun optNullableLong(key: String): Long? {
        val v = map[key] ?: return null
        return when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }

    fun optBoolean(key: String, default: Boolean = false): Boolean {
        val v = map[key] ?: return default
        return when (v) {
            is Boolean -> v
            is String -> v.equals("true", ignoreCase = true)
            else -> default
        }
    }

    fun optObj(key: String): JsonObj? = map[key] as? JsonObj

    fun getObj(key: String): JsonObj =
        (map[key] as? JsonObj) ?: throw JsonException("Missing or invalid object field '$key'")

    fun optArr(key: String): JsonArr = (map[key] as? JsonArr) ?: JsonArr()

    internal fun entries(): Set<Map.Entry<String, Any?>> = map.entries

    override fun toString(): String = MiniJson.stringify(this)
}

class JsonArr(private val list: MutableList<Any?> = ArrayList()) {
    fun add(value: Any?): JsonArr {
        list.add(value)
        return this
    }

    val size: Int get() = list.size

    fun getObj(index: Int): JsonObj =
        (list.getOrNull(index) as? JsonObj)
            ?: throw JsonException("Expected object at index $index")

    fun getString(index: Int): String = list.getOrNull(index)?.toString() ?: ""

    fun toStringList(): List<String> = list.mapNotNull { it?.toString() }

    internal fun items(): List<Any?> = list

    override fun toString(): String = MiniJson.stringify(this)
}

object MiniJson {
    private const val MAX_DEPTH = 24

    fun parseObject(input: String): JsonObj {
        val parser = Parser(input)
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw JsonException("Unexpected trailing characters at position ${parser.pos}")
        }
        return value as? JsonObj ?: throw JsonException("Root JSON value must be an object")
    }

    fun stringify(value: Any?): String {
        val sb = StringBuilder(256)
        writeValue(sb, value)
        return sb.toString()
    }

    private fun writeValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is Float -> {
                if (value.isNaN() || value.isInfinite()) sb.append("null") else sb.append(value.toString())
            }
            is JsonObj -> {
                sb.append('{')
                var first = true
                for ((k, v) in value.entries()) {
                    if (!first) sb.append(',')
                    first = false
                    writeEscapedString(sb, k)
                    sb.append(':')
                    writeValue(sb, v)
                }
                sb.append('}')
            }
            is JsonArr -> {
                sb.append('[')
                val items = value.items()
                for (i in items.indices) {
                    if (i > 0) sb.append(',')
                    writeValue(sb, items[i])
                }
                sb.append(']')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(sb, item)
                }
                sb.append(']')
            }
            else -> writeEscapedString(sb, value.toString())
        }
    }

    private fun writeEscapedString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (i in s.indices) {
            when (val c = s[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        val hex = c.code.toString(16).padStart(4, '0')
                        sb.append(hex)
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        var pos: Int = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                val c = src[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++
                } else {
                    break
                }
            }
        }

        fun parseValue(depth: Int): Any? {
            if (depth > MAX_DEPTH) {
                throw JsonException("Maximum JSON nesting depth ($MAX_DEPTH) exceeded")
            }
            skipWhitespace()
            if (isAtEnd()) throw JsonException("Unexpected end of JSON input")
            return when (src[pos]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw JsonException("Unexpected character '${src[pos]}' at position $pos")
            }
        }

        private fun parseObject(depth: Int): JsonObj {
            pos++ // '{'
            val obj = JsonObj()
            skipWhitespace()
            if (!isAtEnd() && src[pos] == '}') {
                pos++
                return obj
            }
            while (true) {
                skipWhitespace()
                if (isAtEnd() || src[pos] != '"') {
                    throw JsonException("Expected string key at position $pos")
                }
                val key = parseString()
                skipWhitespace()
                if (isAtEnd() || src[pos] != ':') {
                    throw JsonException("Expected ':' after key '$key' at position $pos")
                }
                pos++
                val value = parseValue(depth)
                obj.put(key, value)
                skipWhitespace()
                if (isAtEnd()) throw JsonException("Unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return obj
                    }
                    else -> throw JsonException("Expected ',' or '}' at position $pos")
                }
            }
        }

        private fun parseArray(depth: Int): JsonArr {
            pos++ // '['
            val arr = JsonArr()
            skipWhitespace()
            if (!isAtEnd() && src[pos] == ']') {
                pos++
                return arr
            }
            while (true) {
                arr.add(parseValue(depth))
                skipWhitespace()
                if (isAtEnd()) throw JsonException("Unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return arr
                    }
                    else -> throw JsonException("Expected ',' or ']' at position $pos")
                }
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) throw JsonException("Unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw JsonException("Invalid unicode escape")
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw JsonException("Invalid hex '$hex' in unicode escape")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw JsonException("Invalid escape character '\\$esc'")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw JsonException("Unescaped control char in JSON string")
                        sb.append(c)
                    }
                }
            }
            throw JsonException("Unterminated JSON string")
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (src.regionMatches(pos, expected, 0, expected.length)) {
                pos += expected.length
                return result
            }
            throw JsonException("Invalid literal at position $pos, expected '$expected'")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            if (pos >= src.length || src[pos] !in '0'..'9') {
                throw JsonException("Invalid number at position $start")
            }
            while (pos < src.length && src[pos] in '0'..'9') pos++
            var isDecimal = false
            if (pos < src.length && src[pos] == '.') {
                isDecimal = true
                pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw JsonException("Invalid fraction in number at position $start")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            if (pos < src.length && (src[pos] == 'e' || src[pos] == 'E')) {
                isDecimal = true
                pos++
                if (pos < src.length && (src[pos] == '+' || src[pos] == '-')) pos++
                if (pos >= src.length || src[pos] !in '0'..'9') {
                    throw JsonException("Invalid exponent in number at position $start")
                }
                while (pos < src.length && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            return if (isDecimal) {
                token.toDoubleOrNull() ?: throw JsonException("Malformed decimal '$token'")
            } else {
                token.toLongOrNull() ?: token.toDoubleOrNull()
                    ?: throw JsonException("Malformed integer '$token'")
            }
        }
    }
}
