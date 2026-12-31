package com.anydown.downloader.domain

/**
 * Just enough JSON handling to pull fields out of embedded blobs.
 *
 * Deliberately not `org.json`: that class is a stub in Android's JVM unit-test
 * classpath, so every method returns a default and the parsers become
 * untestable. These helpers are pure Kotlin, so the resolvers they support can
 * be tested properly in CI — which matters more here than elsewhere, because
 * scraped markup is the part most likely to be wrong.
 *
 * Not a general JSON parser and not trying to be. It reads specific fields out
 * of documents whose shape is known.
 */
object JsonLite {

    /** Resolve JSON/JS string escapes: `\/`, `\uXXXX`, `\"`, `\\` and friends. */
    fun unescape(text: String): String {
        if ('\\' !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c != '\\' || i == text.lastIndex) {
                out.append(c); i++; continue
            }
            when (val next = text[i + 1]) {
                '/' -> { out.append('/'); i += 2 }
                '"' -> { out.append('"'); i += 2 }
                '\\' -> { out.append('\\'); i += 2 }
                'n' -> { out.append('\n'); i += 2 }
                'r' -> { out.append('\r'); i += 2 }
                't' -> { out.append('\t'); i += 2 }
                'b' -> { out.append('\b'); i += 2 }
                'f' -> { out.append('\u000C'); i += 2 }
                'u' -> {
                    val hex = text.substring(i + 2, minOf(i + 6, text.length))
                    val code = hex.toIntOrNull(16)
                    if (hex.length == 4 && code != null) {
                        out.append(code.toChar()); i += 6
                    } else {
                        out.append(next); i += 2
                    }
                }
                else -> { out.append(next); i += 2 }
            }
        }
        return out.toString()
    }

    /** First `"key":"value"` in [json], unescaped. Null when absent. */
    fun string(json: String, key: String): String? {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(marker, from)
            if (at < 0) return null
            var i = at + marker.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') { from = at + marker.length; continue }
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != '"') { from = at + marker.length; continue }
            val end = endOfString(json, i)
            if (end < 0) return null
            return unescape(json.substring(i + 1, end))
        }
    }

    /** First numeric `"key":123` in [json]. Also accepts `"key":"123"`. */
    fun long(json: String, key: String): Long? {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(marker, from)
            if (at < 0) return null
            var i = at + marker.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') { from = at + marker.length; continue }
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == '"') {
                val end = endOfString(json, i)
                if (end < 0) return null
                return json.substring(i + 1, end).trim().toLongOrNull()
            }
            val start = i
            while (i < json.length && (json[i].isDigit() || json[i] == '-')) i++
            return json.substring(start, i).toLongOrNull()
        }
    }

    fun int(json: String, key: String): Int? = long(json, key)?.toInt()

    /**
     * The objects inside the array at `"key":[ … ]`, each as raw JSON text.
     *
     * Nesting- and string-aware, so an object containing its own arrays or a
     * `}` inside a string value doesn't split it in the wrong place.
     */
    fun objectsIn(json: String, key: String): List<String> {
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(marker, from)
            if (at < 0) return emptyList()
            var i = at + marker.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != ':') { from = at + marker.length; continue }
            i++
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length || json[i] != '[') { from = at + marker.length; continue }
            val close = matchingBracket(json, i)
            if (close < 0) return emptyList()
            return splitObjects(json.substring(i + 1, close))
        }
    }

    /** Every occurrence of the array at `"key":[…]`, flattened. */
    fun allObjectsIn(json: String, key: String): List<String> {
        val result = mutableListOf<String>()
        val marker = "\"$key\""
        var from = 0
        while (true) {
            val at = json.indexOf(marker, from)
            if (at < 0) return result
            var i = at + marker.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == ':') {
                i++
                while (i < json.length && json[i].isWhitespace()) i++
                if (i < json.length && json[i] == '[') {
                    val close = matchingBracket(json, i)
                    if (close > 0) {
                        result += splitObjects(json.substring(i + 1, close))
                        from = close
                        continue
                    }
                }
            }
            from = at + marker.length
        }
    }

    /** Every quoted text in [json], as it's written there. */
    fun stringsIn(json: String): Sequence<String> = sequence {
        var i = json.indexOf('"')
        while (i >= 0) {
            val end = endOfString(json, i)
            if (end < 0) break
            yield(json.substring(i + 1, end))
            i = json.indexOf('"', end + 1)
        }
    }

    /** An object that has [value] itself, not in something inside it, and where it is. */
    data class Coded(val value: String, val range: IntRange)

    /** Every object in [json] with a text [key] of its own, in the order they end. */
    fun objectsWith(json: String, key: String): List<Coded> {
        val result = mutableListOf<Coded>()
        // For each bracket that's open: where, and the value found in it.
        val open = ArrayDeque<Pair<Int, String?>>()
        var i = 0
        while (i < json.length) {
            when (json[i]) {
                '{', '[' -> open.addLast(i to null)
                '}', ']' -> open.removeLastOrNull()?.let { (start, value) ->
                    if (value != null && json[start] == '{') result += Coded(value, start..i)
                }
                '"' -> {
                    val end = endOfString(json, i)
                    if (end < 0) return result
                    val isKey = end - i - 1 == key.length && json.startsWith(key, i + 1)
                    i = end
                    if (isKey) valueAfter(json, end)?.let { value ->
                        open.removeLastOrNull()?.let { open.addLast(it.first to value) }
                    }
                }
            }
            i++
        }
        return result
    }

    /** The text that follows the key ending at [end], if it's text. */
    private fun valueAfter(json: String, end: Int): String? {
        var i = end + 1
        while (i < json.length && json[i].isWhitespace()) i++
        if (json.getOrNull(i) != ':') return null
        i++
        while (i < json.length && json[i].isWhitespace()) i++
        if (json.getOrNull(i) != '"') return null
        val close = endOfString(json, i)
        return if (close < 0) null else unescape(json.substring(i + 1, close))
    }

    /** Where each array at `"key":[…]` within [range] is. */
    fun arraysIn(json: String, key: String, range: IntRange): List<IntRange> {
        val found = mutableListOf<IntRange>()
        for (match in Regex("\"${Regex.escape(key)}\"\\s*:\\s*\\[").findAll(json, range.first)) {
            if (match.range.last > range.last) break
            val close = matchingBracket(json, match.range.last)
            if (close > 0) found += match.range.last..close
        }
        return found
    }

    /** Top-level `{…}` objects within an array body. */
    fun splitObjects(body: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var start = -1
        var inString = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (inString) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inString = false
                i++; continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> { if (depth == 0) start = i; depth++ }
                '}' -> {
                    depth--
                    if (depth == 0 && start >= 0) {
                        out += body.substring(start, i + 1)
                        start = -1
                    }
                }
            }
            i++
        }
        return out
    }

    /** Index of the closing bracket matching the `[` or `{` at [open]. */
    private fun matchingBracket(text: String, open: Int): Int {
        val opener = text[open]
        val closer = if (opener == '[') ']' else '}'
        var depth = 0
        var inString = false
        var i = open
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c == '\\') { i += 2; continue }
                if (c == '"') inString = false
                i++; continue
            }
            when (c) {
                '"' -> inString = true
                opener -> depth++
                closer -> {
                    depth--
                    if (depth == 0) return i
                }
            }
            i++
        }
        return -1
    }

    /** Index of the quote closing the string that opens at [open]. */
    private fun endOfString(text: String, open: Int): Int {
        var i = open + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i
                else -> i++
            }
        }
        return -1
    }
}
