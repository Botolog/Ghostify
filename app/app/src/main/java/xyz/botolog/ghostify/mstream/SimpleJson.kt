package xyz.botolog.ghostify.mstream

/**
 * Small, dependency-free JSON reader/writer for the mStream API.
 *
 * Ghostify avoids adding a JSON library just for one integration, and the
 * Android SDK's `org.json` classes are stubs in JVM unit tests. Parsed values
 * are plain Kotlin values: [Map] (String keys), [List], [String], [Long],
 * [Double], [Boolean] or `null`.
 */
object SimpleJson {

    /** Thrown when a JSON document is malformed. */
    class ParseException(message: String) : IllegalArgumentException(message)

    /** Serializes [value] to a compact JSON string. */
    fun stringify(value: Any?): String = StringBuilder().also { append(it, value) }.toString()

    /** Parses [text] into plain Kotlin values, throwing [ParseException] on bad input. */
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.readValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw ParseException("Unexpected trailing JSON content")
        return value
    }

    private fun append(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> appendString(out, value)
            is Boolean -> out.append(value)
            is Number -> {
                if (value is Double && !value.isFinite()) {
                    out.append("null")
                } else {
                    out.append(value)
                }
            }
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((rawKey, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    appendString(out, rawKey.toString())
                    out.append(':')
                    append(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    append(out, item)
                }
                out.append(']')
            }
            is Array<*> -> append(out, value.asList())
            else -> appendString(out, value.toString())
        }
    }

    private fun appendString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        out.append("\\u")
                        out.append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(ch)
                    }
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index] in WHITESPACE) index++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw ParseException("Unexpected end of JSON")
            return when (val ch = text[index]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw ParseException("Unexpected character '$ch' at $index")
            }
        }

        private fun readObject(): Map<String, Any?> {
            index++ // {
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                index++
                return result
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw ParseException("Expected object key at $index")
                val key = readString()
                skipWhitespace()
                if (peek() != ':') throw ParseException("Expected ':' at $index")
                index++
                result[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return result
                    }
                    else -> throw ParseException("Expected ',' or '}' at $index")
                }
            }
        }

        private fun readArray(): List<Any?> {
            index++ // [
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                index++
                return result
            }
            while (true) {
                result.add(readValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return result
                    }
                    else -> throw ParseException("Expected ',' or ']' at $index")
                }
            }
        }

        private fun readString(): String {
            index++ // opening quote
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (atEnd()) throw ParseException("Unterminated escape")
                        when (val esc = text[index++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) throw ParseException("Bad unicode escape")
                                val hex = text.substring(index, index + 4)
                                val code = hex.toIntOrNull(16) ?: throw ParseException("Bad unicode escape")
                                out.append(code.toChar())
                                index += 4
                            }
                            else -> throw ParseException("Bad escape '\\$esc'")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) throw ParseException("Unescaped control character")
                        out.append(ch)
                    }
                }
            }
            throw ParseException("Unterminated string")
        }

        private fun readLiteral(literal: String, value: Any?): Any? {
            if (!text.startsWith(literal, index)) throw ParseException("Invalid literal at $index")
            index += literal.length
            return value
        }

        private fun readNumber(): Number {
            val start = index
            if (peek() == '-') index++
            while (index < text.length && text[index].isDigit()) index++
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                index++
                while (index < text.length && text[index].isDigit()) index++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                index++
                if (peek() == '+' || peek() == '-') index++
                while (index < text.length && text[index].isDigit()) index++
            }
            val raw = text.substring(start, index)
            if (raw == "-" || raw.isEmpty()) throw ParseException("Invalid number")
            return if (isFloat) {
                raw.toDoubleOrNull() ?: throw ParseException("Invalid number '$raw'")
            } else {
                raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: throw ParseException("Invalid number '$raw'")
            }
        }

        private fun peek(): Char? = if (index < text.length) text[index] else null
    }

    private val WHITESPACE = setOf(' ', '\t', '\n', '\r')
}
