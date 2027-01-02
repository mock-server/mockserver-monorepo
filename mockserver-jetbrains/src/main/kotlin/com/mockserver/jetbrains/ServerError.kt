package com.mockserver.jetbrains

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * The error in a failed MockServer response, in the server's own words.
 *
 * A 10.x server answers with its error format (https://www.mock-server.com/mock_server/errors.html): JSON with
 * `message`, `kind`, `problems`, `fix`, `docs` and `text`, or the same error as text whose last lines are
 * `kind: <KIND>` and `docs: <url>`. An older server (9.x) answers with plain text or a `{ "error": ... }` envelope.
 * [parse] only finds the parts and never rewords a message. Keep in step with mockserver-ui `serverError.ts`.
 * Nothing here is escaped or masked: show an error through [MockServerNotifier.serverError].
 */
data class ServerError(
    val status: Int,
    /** One line saying what is wrong. */
    val message: String,
    /** The raw response body, exactly as received. */
    val body: String,
    /** Such as `INVALID_EXPECTATION`; absent from an older server. */
    val kind: String? = null,
    /** The hint for the one problem [message] already names. */
    val hint: String? = null,
    val fix: String? = null,
    val problems: List<Problem> = emptyList(),
    val problemsNotShown: Int? = null,
    val example: String? = null,
    val setting: Setting? = null,
    val docs: String? = null,
    val correlationId: String? = null,
    /** The whole text the server sent, when it says more than [message]. */
    val details: String? = null,
) {

    /** One problem the server listed; [headline] is the line as the server's text form shows it. */
    data class Problem(
        val message: String,
        val headline: String,
        val kind: String? = null,
        val location: String? = null,
        val pointer: String? = null,
        val expected: String? = null,
        val found: String? = null,
        val branch: String? = null,
        val hint: String? = null,
    )

    data class Setting(val name: String, val value: String?)

    /**
     * True when the server does not offer what was asked for: an unknown endpoint, a feature turned off, or one
     * this deployment does not support. Read from the kind and status, never from the text.
     */
    val isFeatureUnavailable: Boolean
        get() = if (kind != null) kind in UNAVAILABLE_KINDS else status == 404 || status == 501

    /**
     * The short form for a notification: [message], its hint, up to [maxProblems] problems with their hints, how
     * many more there are, and the fix. Plain text, not escaped.
     */
    fun summary(maxProblems: Int = MAX_SUMMARY_PROBLEMS): String {
        val out = StringBuilder(message)
        hint?.let { out.append("\nHint: ").append(it) }
        for (problem in problems.take(maxProblems)) {
            out.append("\n - ").append(problem.headline)
            problem.hint?.let { out.append("\n   Hint: ").append(it) }
        }
        val more = maxOf(problems.size - maxProblems, 0) + (problemsNotShown ?: 0)
        if (more > 0) out.append("\n - and ").append(more).append(" more not shown")
        fix?.let { out.append("\nFix: ").append(it) }
        return out.toString()
    }

    companion object {

        const val MAX_SUMMARY_PROBLEMS = 3

        private val UNAVAILABLE_KINDS = setOf("UNKNOWN_ENDPOINT", "FEATURE_DISABLED", "NOT_SUPPORTED")

        private val KIND_LINE = Regex("kind: ([A-Z][A-Z0-9_]*)")
        private val DOCS_LINE = Regex("docs: (\\S+)")
        private val NOT_SHOWN_LINE = Regex(" - and (\\d+) more not shown")

        // An older server's schema errors list each problem as `- $.path: message`.
        private val LEGACY_PROBLEM_LINE = Regex("\\s*-\\s+(\\$\\S*?):\\s+(.+)")

        // C0 controls other than tab and newline, DEL, C1 controls, and the bidirectional formatting characters.
        private val HIDDEN_CHARACTERS = Regex("[\\u0000-\\u0008\\u000b-\\u001f\\u007f-\\u009f\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]")

        /** The server's error for a failed response's [status] and [body]. */
        fun parse(status: Int, body: String?): ServerError {
            val raw = body ?: ""
            val trimmed = raw.trim()
            val statusLine = "HTTP $status"
            if (trimmed.isEmpty()) return ServerError(status = status, message = statusLine, body = raw)
            val json = parseObject(trimmed)
            return if (json != null) fromJson(status, raw, json, statusLine) else fromText(status, raw)
        }

        /** The server's error in [result]. */
        fun of(result: MockServerRestClient.Result): ServerError = parse(result.status, result.body)

        /**
         * [text] with control and bidirectional characters shown as `\uXXXX`, as a 10.x server already escapes
         * them, so text from an older server cannot reorder or hide what is around it.
         */
        fun visibleText(text: String): String =
            HIDDEN_CHARACTERS.replace(text) { "\\u" + it.value[0].code.toString(16).padStart(4, '0') }

        private fun parseObject(text: String): JsonObject? {
            if (!text.startsWith("{")) return null
            return try {
                JsonParser.parseString(text).takeIf { it.isJsonObject }?.asJsonObject
            } catch (_: Exception) {
                null
            }
        }

        private fun str(value: JsonElement?): String? =
            if (value != null && value.isJsonPrimitive && value.asJsonPrimitive.isString) value.asString.takeIf { it.isNotBlank() } else null

        private fun firstLine(text: String): String =
            text.split("\n").firstOrNull { it.isNotBlank() }?.trim() ?: text.trim()

        private fun fromJson(status: Int, body: String, json: JsonObject, statusLine: String): ServerError {
            val kind = str(json.get("kind"))
            val houseMessage = str(json.get("message"))
            if (kind != null && houseMessage != null) {
                val problems = json.get("problems")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull(::toProblem) ?: emptyList()
                val text = str(json.get("text")) ?: body
                val inMessage = problems.size == 1 && houseMessage.endsWith(problems[0].headline)
                val setting = json.get("setting")?.takeIf { it.isJsonObject }?.asJsonObject
                val notShown = json.get("problemsNotShown")
                return ServerError(
                    status = status,
                    body = body,
                    kind = kind,
                    message = houseMessage,
                    hint = if (inMessage) problems[0].hint else null,
                    problems = if (inMessage) emptyList() else problems,
                    problemsNotShown = if (notShown != null && notShown.isJsonPrimitive && notShown.asJsonPrimitive.isNumber) notShown.asInt else null,
                    fix = str(json.get("fix")),
                    example = str(json.get("example")),
                    setting = setting?.let { s -> str(s.get("name"))?.let { Setting(it, str(s.get("value"))) } },
                    docs = str(json.get("docs")),
                    correlationId = str(json.get("correlationId")),
                    details = if (text.trim() != houseMessage.trim()) text else null,
                )
            }
            // An older `{ "error": "..." }`, `{ "error": { "message": "..." } }` or `{ "message": "..." }` envelope.
            val nested = json.get("error")?.takeIf { it.isJsonObject }?.asJsonObject
            val envelope = str(json.get("error")) ?: str(nested?.get("message")) ?: houseMessage
            if (envelope != null) {
                val message = firstLine(envelope)
                return ServerError(
                    status = status,
                    body = body,
                    kind = kind,
                    message = message,
                    hint = str(json.get("hint")),
                    fix = str(json.get("fix")),
                    details = if (envelope.trim() != message) envelope else null,
                )
            }
            return ServerError(status = status, body = body, kind = kind, message = statusLine, details = body)
        }

        private fun toProblem(value: JsonElement): Problem? {
            if (!value.isJsonObject) return null
            val p = value.asJsonObject
            val message = str(p.get("message")) ?: return null
            val location = str(p.get("location"))
            val branch = str(p.get("branch"))
            return Problem(
                message = message,
                headline = (location?.let { "$it: " } ?: "") + message + (branch?.let { " ($it)" } ?: ""),
                kind = str(p.get("kind")),
                location = location,
                pointer = str(p.get("pointer")),
                expected = str(p.get("expected")),
                found = str(p.get("found")),
                branch = branch,
                hint = str(p.get("hint")),
            )
        }

        private fun fromText(status: Int, body: String): ServerError {
            val lines = body.replace("\r\n", "\n").trimEnd('\n').split("\n")
            val last = lines.size - 1
            val kindMatch = if (last >= 1) KIND_LINE.matchEntire(lines[last - 1]) else null
            val docsMatch = if (last >= 1) DOCS_LINE.matchEntire(lines[last]) else null
            if (kindMatch != null && docsMatch != null) {
                return fromHouseText(status, body, lines.subList(0, last - 1), kindMatch.groupValues[1], docsMatch.groupValues[1])
            }
            val message = firstLine(body)
            val problems = lines.mapNotNull { line ->
                LEGACY_PROBLEM_LINE.matchEntire(line)?.let {
                    val (location, problem) = it.destructured
                    Problem(message = problem, headline = "$location: $problem", location = location)
                }
            }
            return ServerError(
                status = status,
                body = body,
                message = message,
                problems = problems,
                details = if (body.trim() != message) body else null,
            )
        }

        private fun fromHouseText(status: Int, body: String, lines: List<String>, kind: String, docs: String): ServerError {
            val problems = mutableListOf<Problem>()
            var hint: String? = null
            var fix: String? = null
            var problemsNotShown: Int? = null
            var setting: Setting? = null
            var correlationId: String? = null
            val example = mutableListOf<String>()
            var inExample = false
            for (line in lines.drop(1)) {
                if (inExample && line.startsWith("  ")) {
                    example.add(line.substring(2))
                    continue
                }
                inExample = false
                val notShown = NOT_SHOWN_LINE.matchEntire(line)
                when {
                    notShown != null -> problemsNotShown = notShown.groupValues[1].toIntOrNull()
                    line.startsWith(" - ") -> line.substring(3).let { problems.add(Problem(message = it, headline = it)) }
                    line.startsWith("   hint: ") && problems.isNotEmpty() ->
                        problems[problems.size - 1] = problems.last().copy(hint = line.substring(9))
                    line.startsWith("  hint: ") && problems.isEmpty() -> hint = line.substring(8)
                    line.startsWith("fix: ") -> fix = line.substring(5)
                    line == "example:" -> inExample = true
                    line.startsWith("setting: ") -> {
                        val parts = line.substring(9).split("=")
                        setting = Setting(parts[0], if (parts.size > 1) parts.drop(1).joinToString("=") else null)
                    }
                    line.startsWith("correlation id: ") -> correlationId = line.substring(16)
                }
            }
            return ServerError(
                status = status,
                body = body,
                kind = kind,
                message = lines.firstOrNull() ?: "",
                hint = hint,
                fix = fix,
                problems = problems,
                problemsNotShown = problemsNotShown,
                example = example.takeIf { it.isNotEmpty() }?.joinToString("\n"),
                setting = setting,
                docs = docs,
                correlationId = correlationId,
                details = body,
            )
        }
    }
}

/** A MockServer response that failed; [error] is what the server said. */
class ServerErrorException(val error: ServerError) : RuntimeException(error.message)
