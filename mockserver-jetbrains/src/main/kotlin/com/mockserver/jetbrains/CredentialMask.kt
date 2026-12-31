package com.mockserver.jetbrains

/**
 * Masks the values of credential-named headers in free text, such as a MockServer error
 * body echoing an expectation. One linear pass with a step budget and no regular
 * expressions or recursion, so a long or malformed value cannot overflow the stack.
 * Keep in step with mockserver-vscode `credentialMask.ts`.
 */
object CredentialMask {

    const val REDACTED = "***REDACTED***"

    // The server's default credential-named headers (FixtureRedactor.DEFAULT_SENSITIVE_HEADERS).
    private val SENSITIVE_NAMES = listOf("authorization", "proxy-authorization", "x-api-key", "api-key", "cookie", "set-cookie")

    /** Read as no character, so any character in the text, NUL included, is data. */
    private const val END = -1

    // A verify failure's diff section quotes recorded header and cookie values without their names.
    private const val DIFF_START = "closest match diff:"
    private const val DIFF_END = "verification summary:"
    const val DIFF_WITHHELD = "closest match diff: not shown here, because it can quote credentials; see the MockServer dashboard\n\n"
    const val MATCH_FAILURE_WITHHELD = "(a match failure is not shown here, because it can quote credentials)"

    /** [text] without verify diff sections, and with any other match-failure line replaced, since neither can be masked by name. */
    fun withoutMatchDiffs(text: String): String {
        val out = StringBuilder()
        var from = 0
        // The summary is the body's last section, so its last line-start marker ends the diff even if a value quotes it.
        val summary = text.lastIndexOf("\n" + DIFF_END)
        var start = text.indexOf(DIFF_START)
        while (start >= 0) {
            out.append(text, from, start).append(DIFF_WITHHELD)
            from = if (summary > start) summary + 1 else text.length
            start = text.indexOf(DIFF_START, from)
        }
        out.append(text, from, text.length)
        return out.split("\n").joinToString("\n") { if (it.contains("match failed")) MATCH_FAILURE_WITHHELD else it }
    }

    /**
     * [text] with the value after each credential-named header masked. Handles JSON maps
     * (`"Authorization": [...]` or `"…"`), MockServer `{"name": …, "values": [...]}` entries in
     * either key order, the whole value of a `"cookies"` key (MockServer repeats each Cookie and
     * Set-Cookie value there), the same JSON escaped inside a JSON string, and `Name: value` text,
     * masked to the end of its line or the enclosing string. A verify failure's closest-match diff,
     * and any other match-failure line, is withheld. Throws only if the step budget runs out.
     */
    fun maskCredentialHeaders(text: String): String = Scan(withoutMatchDiffs(text)).run()

    private class Scan(private val text: String) {
        private val n = text.length
        private var steps = 0L
        private val budget = 20L * n + 1000

        /** Next char code when [text] is read [level] JSON-string levels deep; at level 1 an unescaped `"` reads as END. */
        private fun read(k: Int, level: Int): Pair<Int, Int> {
            if (++steps > budget) throw IllegalStateException("credential masking step budget exceeded")
            if (k >= n) return END to n
            if (level == 1) {
                if (text[k] == '\\' && k + 1 < n) return text[k + 1].code to k + 2
                if (text[k] == '"') return END to k
            }
            return text[k].code to k + 1
        }

        private fun skipSpace(start: Int, level: Int): Int {
            var k = start
            while (true) {
                val (c, next) = read(k, level)
                if (c != ' '.code && c != '\t'.code && c != '\r'.code && c != '\n'.code) return k
                k = next
            }
        }

        /** [k] is at an opening quote; returns the index after the closing quote (or where the text ends). */
        private fun stringEnd(k: Int, level: Int): Int {
            var p = read(k, level).second
            var escaped = false
            while (true) {
                val (c, next) = read(p, level)
                if (c == END) return p
                if (escaped) escaped = false
                else if (c == '\\'.code) escaped = true
                else if (c == '"'.code) return next
                p = next
            }
        }

        private fun valueEnd(k: Int, level: Int): Int {
            val (first, afterFirst) = read(k, level)
            if (first == '"'.code) return stringEnd(k, level)
            var p = k
            if (first == '['.code || first == '{'.code) {
                var depth = 1
                p = afterFirst
                while (true) {
                    val (c, next) = read(p, level)
                    if (c == END) return p
                    if (c == '"'.code) {
                        p = stringEnd(p, level)
                        continue
                    }
                    if (c == '['.code || c == '{'.code) depth++
                    else if ((c == ']'.code || c == '}'.code) && --depth == 0) return next
                    p = next
                }
            }
            while (true) {
                val (c, next) = read(p, level)
                if (c == END || c == ','.code || c == '}'.code || c == ']'.code || c == '\r'.code || c == '\n'.code) return p
                p = next
            }
        }

        /** The decoded JSON string starting at [k] and the index after it, or null if none starts there. */
        private fun quoted(k: Int, level: Int): Pair<String, Int>? {
            if (read(k, level).first != '"'.code) return null
            val end = stringEnd(k, level)
            val value = StringBuilder()
            var p = read(k, level).second
            while (p < end) {
                val (c, next) = read(p, level)
                if (c != END) value.append(c.toChar())
                p = next
            }
            return value.dropLast(1).toString() to end
        }

        /** After a key and optional space, expects `:` and returns where the value starts. */
        private fun afterColon(k: Int, level: Int): Int? {
            val (c, next) = read(skipSpace(k, level), level)
            return if (c == ':'.code) skipSpace(next, level) else null
        }

        private fun charAt(k: Int): Char? = if (k in 0 until n) text[k] else null

        private fun closesString(start: Int): Boolean {
            var k = start
            while (charAt(k) == ' ' || charAt(k) == '\t') k++
            val c = charAt(k) ?: return true
            return c in ",}]\r\n" || (c == '\\' && (charAt(k + 1) == 'n' || charAt(k + 1) == 'r'))
        }

        private fun isNameChar(k: Int): Boolean =
            charAt(k).let { it != null && (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-') }

        private fun sensitiveNameAt(i: Int): String? {
            if (isNameChar(i - 1)) return null
            return SENSITIVE_NAMES.firstOrNull { text.regionMatches(i, it, 0, it.length, ignoreCase = true) && !isNameChar(i + it.length) }
        }

        /** A credential name ends just before [start]: returns the [start, end) of its value, if any. */
        private fun valueAfterName(start: Int): IntRange? {
            var j = start
            val level = when {
                text.startsWith("\\\"", j) -> 1.also { j += 2 }
                charAt(j) == '"' -> 0.also { j += 1 }
                else -> -1
            }
            if (level < 0) {
                // `Name: value` text, masked to the end of the line or the enclosing string.
                var k = j
                while (charAt(k) == ' ' || charAt(k) == '\t') k++
                if (charAt(k) != ':') return null
                k++
                while (charAt(k) == ' ' || charAt(k) == '\t') k++
                // A `"` ends the value only if no quoted part of the value is open and it is followed
                // by what follows a JSON string (`,` `}` `]` or a line end); `pref="dark"` is masked on.
                var end = k
                var open = false
                while (end < n) {
                    val c = text[end]
                    if (c == '\r' || c == '\n' || (c == '\\' && (charAt(end + 1) == 'n' || charAt(end + 1) == 'r'))) break
                    if (c == '"') {
                        if (!open && closesString(end + 1)) break
                        open = !open
                    }
                    end++
                }
                return if (end > k) k until end else null
            }
            afterColon(j, level)?.let { return it until valueEnd(it, level) }
            // `"name": "Authorization", "values": [...]`
            val (comma, afterComma) = read(skipSpace(j, level), level)
            if (comma != ','.code) return null
            val key = quoted(skipSpace(afterComma, level), level) ?: return null
            if (key.first != "values") return null
            val valuesStart = afterColon(key.second, level) ?: return null
            return valuesStart until valueEnd(valuesStart, level)
        }

        /** At [i], the value of a `"cookies"` key, or `"values": [...], "name": "Authorization"`: the [start, end) to mask. */
        private fun maskedKeyAt(i: Int): IntRange? {
            val key = listOf("cookies", "values").firstOrNull { text.startsWith("\"$it\"", i) || text.startsWith("\\\"$it\\\"", i) }
                ?: return null
            val level = if (text[i] == '\\') 1 else 0
            val start = afterColon(i + key.length + if (level == 1) 4 else 2, level) ?: return null
            val end = valueEnd(start, level)
            // A values array cut off by the end of the text or its string may be a credential's, so it is masked too.
            if (key == "cookies" || (charAt(start) == '[' && charAt(end - 1) != ']')) return start until end
            val (comma, afterComma) = read(skipSpace(end, level), level)
            if (comma != ','.code) return null
            val nameKey = quoted(skipSpace(afterComma, level), level) ?: return null
            if (nameKey.first != "name") return null
            val nameStart = afterColon(nameKey.second, level) ?: return null
            val name = quoted(nameStart, level) ?: return null
            return if (name.first.trimStart('!', '?').lowercase() in SENSITIVE_NAMES) start until end else null
        }

        fun run(): String {
            val out = StringBuilder()
            var copied = 0
            var i = 0
            while (i < n) {
                val name = sensitiveNameAt(i)
                val value = if (name != null) valueAfterName(i + name.length) else maskedKeyAt(i)
                if (value != null) {
                    out.append(text, copied, value.first).append(REDACTED)
                    copied = value.last + 1
                    i = maxOf(copied, i + 1)
                } else {
                    i += name?.length ?: 1
                }
            }
            return out.append(text, copied, n).toString()
        }
    }
}
