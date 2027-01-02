package com.mockserver.jetbrains

import com.google.gson.JsonParser

/**
 * Places the problems of a rejected expectation load on the text that was sent, so the editor can mark each one.
 *
 * The server's JSON error form (asked for with `Accept: application/json`) gives every problem an RFC 6901
 * `pointer`. [place] finds each pointer in one pass over the text: a member at its key (a field that is not allowed,
 * or an object or array value) or its scalar value, an array entry at its value, a pointer that does not resolve at
 * its nearest existing ancestor, and the root at the first character. A later duplicate key wins, as the server reads
 * it. Free of IntelliJ APIs so it is unit-testable; keep in step with mockserver-ui `jsonPointerRange.ts`.
 */
object ProblemPlacement {

    /** Most problems placed, as the server lists at most 25. */
    const val MAX_PLACED_PROBLEMS = 25

    private const val MAX_PART_LENGTH = 500

    data class PointerProblem(val pointer: String, val message: String, val hint: String? = null, val kind: String? = null)

    /** A placed problem: UTF-16 offsets into the text, [end] exclusive, and the text to show. */
    data class Placed(val start: Int, val end: Int, val message: String)

    /** UTF-16 offsets of part of the text, [end] exclusive. */
    data class Span(val start: Int, val end: Int)

    /** The problems of [error] with a pointer; none when its body is not the JSON error form. */
    fun pointerProblems(error: ServerError): List<PointerProblem> {
        val body = error.body.trim()
        if (!body.startsWith("{")) return emptyList()
        val problems = try {
            JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject?.get("problems")
        } catch (_: Exception) {
            null
        }
        if (problems == null || !problems.isJsonArray) return emptyList()
        val placed = mutableListOf<PointerProblem>()
        for (value in problems.asJsonArray) {
            if (placed.size >= MAX_PLACED_PROBLEMS) break
            if (!value.isJsonObject) continue
            val p = value.asJsonObject
            val pointer = p.string("pointer") ?: continue
            val message = p.string("message")?.takeIf { it.isNotBlank() } ?: continue
            placed += PointerProblem(pointer, message, p.string("hint")?.takeIf { it.isNotBlank() }, p.string("kind"))
        }
        return placed
    }

    /** Each problem (at most [MAX_PLACED_PROBLEMS]) placed on [text]. */
    fun place(text: String, problems: List<PointerProblem>): List<Placed> {
        val shown = problems.take(MAX_PLACED_PROBLEMS)
        if (shown.isEmpty()) return emptyList()
        val ranges = resolve(text, shown.map { it.pointer }, shown.map { it.kind == "NOT_ALLOWED" })
        return shown.mapIndexed { i, problem -> Placed(ranges[i].start, ranges[i].end, message(problem)) }
    }

    /** The text for [problem]: its message, then its hint, in the server's words with control characters escaped. */
    fun message(problem: PointerProblem): String {
        val message = ServerError.visibleText(cut(problem.message))
        return if (problem.hint != null) "$message\nHint: ${ServerError.visibleText(cut(problem.hint))}" else message
    }

    /** The tokens of an RFC 6901 pointer, or null when it is not one. */
    fun tokens(pointer: String): List<String>? {
        if (pointer.isEmpty()) return emptyList()
        if (!pointer.startsWith("/")) return null
        return pointer.substring(1).split("/").map { it.replace("~1", "/").replace("~0", "~") }
    }

    /** The span each pointer names in [text]. One pass over [text], whatever the number of pointers. */
    fun resolve(text: String, pointers: List<String>, markKey: List<Boolean> = emptyList()): List<Span> {
        val root = Node(null).apply { seen = true; generation = 1 }
        val paths = pointers.map { pointer ->
            val path = mutableListOf(root)
            for (token in tokens(pointer) ?: emptyList()) {
                path += path.last().children.getOrPut(token) { Node(path.last()) }
            }
            path
        }
        Scanner(text, root).scan()
        return paths.mapIndexed { i, path ->
            var found = root
            for (depth in 1 until path.size) {
                val candidate = path[depth]
                if (!candidate.seen || candidate.parentGeneration != path[depth - 1].generation) break
                found = candidate
            }
            rangeOf(found, root, text, markKey.getOrElse(i) { false } && found === path.last())
        }
    }

    private class Node(val parent: Node?) {
        val children = HashMap<String, Node>()
        var seen = false
        var generation = 0
        var parentGeneration = 0
        var keyStart = -1
        var keyEnd = -1
        var valueStart = -1
        var valueEnd = -1
        var container = false
        var entry = false
    }

    private fun rangeOf(found: Node, root: Node, text: String, key: Boolean): Span {
        if (found === root || found.valueStart < 0 && (found.entry || found.keyStart < 0)) {
            val start = if (root.valueStart >= 0) root.valueStart else firstNonSpace(text)
            return Span(start, minOf(start + 1, text.length))
        }
        if (!found.entry && (key || found.container || found.valueEnd < 0)) return Span(found.keyStart, found.keyEnd)
        if (found.container || found.valueEnd < 0) return Span(found.valueStart, minOf(found.valueStart + 1, text.length))
        return Span(found.valueStart, found.valueEnd)
    }

    private fun firstNonSpace(text: String): Int {
        for (i in text.indices) if (text[i] > ' ') return i
        return 0
    }

    private fun cut(text: String): String {
        if (text.length <= MAX_PART_LENGTH) return text
        val end = if (Character.isHighSurrogate(text[MAX_PART_LENGTH - 1])) MAX_PART_LENGTH - 1 else MAX_PART_LENGTH
        return text.substring(0, end) + "… (${text.length - end} more characters not shown)"
    }

    private fun com.google.gson.JsonObject.string(name: String): String? {
        val value = get(name)
        return if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString else null
    }

    private class Frame(val array: Boolean, val node: Node?) {
        var index = 0
    }

    /** Reads JSON iteratively (deep nesting cannot overflow the stack), skipping comments and trailing commas. */
    private class Scanner(private val text: String, private val root: Node) {
        private var pos = 0
        private var generation = 1
        private val stack = ArrayList<Frame>()

        fun scan() {
            if (!beginValue(root)) return
            var afterOpen = stack.isNotEmpty()
            while (stack.isNotEmpty()) {
                val frame = stack.last()
                skipSpace()
                if (pos >= text.length) return
                val close = if (frame.array) ']' else '}'
                if (text[pos] == close) {
                    pos++
                    stack.removeAt(stack.size - 1)
                    frame.node?.valueEnd = pos
                    afterOpen = false
                    continue
                }
                if (!afterOpen) {
                    if (text[pos] != ',') return
                    pos++
                    skipSpace()
                    if (pos < text.length && text[pos] == close) continue
                }
                afterOpen = false
                if (frame.array) {
                    val child = frame.node?.children?.get(frame.index.toString())
                    frame.index++
                    if (child != null) {
                        seen(child, frame.node)
                        child.entry = true
                    }
                    if (!beginValue(child)) return
                } else {
                    if (pos >= text.length || text[pos] != '"') return
                    val keyStart = pos
                    val keyEnd = stringEnd(pos)
                    if (keyEnd < 0) return
                    pos = keyEnd
                    val child = if (frame.node != null && frame.node.children.isNotEmpty()) frame.node.children[decodeKey(keyStart, keyEnd)] else null
                    if (child != null) {
                        seen(child, frame.node!!)
                        child.keyStart = keyStart
                        child.keyEnd = keyEnd
                    }
                    skipSpace()
                    if (pos >= text.length || text[pos] != ':') return
                    pos++
                    if (!beginValue(child)) return
                }
                if (stack.lastOrNull() !== frame) afterOpen = true
            }
        }

        private fun seen(child: Node, parent: Node) {
            child.seen = true
            child.generation = ++generation
            child.parentGeneration = parent.generation
            child.container = false
            child.valueStart = -1
            child.valueEnd = -1
        }

        private fun beginValue(target: Node?): Boolean {
            skipSpace()
            if (pos >= text.length) return false
            val c = text[pos]
            target?.valueStart = pos
            if (c == '{' || c == '[') {
                target?.container = true
                stack += Frame(c == '[', target)
                pos++
                return true
            }
            if (c == '"') {
                val end = stringEnd(pos)
                if (end < 0) return false
                pos = end
            } else {
                val start = pos
                while (pos < text.length && text[pos] !in ",]} \t\n\r/") pos++
                if (pos == start) return false
            }
            target?.valueEnd = pos
            return true
        }

        private fun skipSpace() {
            while (pos < text.length) {
                val c = text[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++
                } else if (c == '/' && pos + 1 < text.length && text[pos + 1] == '/') {
                    while (pos < text.length && text[pos] != '\n') pos++
                } else if (c == '/' && pos + 1 < text.length && text[pos + 1] == '*') {
                    val end = text.indexOf("*/", pos + 2)
                    pos = if (end < 0) text.length else end + 2
                } else {
                    return
                }
            }
        }

        private fun stringEnd(from: Int): Int {
            var i = from + 1
            while (i < text.length) {
                when (text[i]) {
                    '\\' -> i += 2
                    '"' -> return i + 1
                    else -> i++
                }
            }
            return -1
        }

        private fun decodeKey(start: Int, end: Int): String {
            val raw = text.substring(start, end)
            if (!raw.contains('\\')) return raw.substring(1, raw.length - 1)
            return try {
                JsonParser.parseString(raw).asString
            } catch (_: Exception) {
                raw.substring(1, raw.length - 1)
            }
        }
    }
}
