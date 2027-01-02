// Reads a failed MockServer response into the server's own error. Kept free of the
// `vscode` API so it can be unit-tested directly. Mirrors the dashboard's
// mockserver-ui/src/lib/serverError.ts: keep the parsing rules and field names in step.
//
// A 10.x server answers with its error format (https://www.mock-server.com/mock_server/errors.html):
// JSON with `message`, `kind`, `problems`, `fix`, `docs` and `text`, or the same error as text whose
// last lines are `kind: <KIND>` and `docs: <url>`. An older server (9.x) answers with plain text or a
// `{ "error": ... }` envelope. Nothing here rewords the server's words; it only finds the parts.

/** One problem the server listed. `headline` is the line as the server's text form shows it. */
export interface ErrorProblem {
    message: string;
    headline: string;
    kind?: string;
    schemaType?: string;
    keyword?: string;
    location?: string;
    pointer?: string;
    expected?: string;
    found?: string;
    branch?: string;
    hint?: string;
}

export interface ServerErrorFields {
    status: number;
    /** The response body exactly as received. */
    body: string;
    /** One line saying what is wrong, in the server's words. */
    message: string;
    /** The server's error kind, such as `INVALID_EXPECTATION`; absent from an older server. */
    kind?: string;
    /** The hint for the one problem the message already names. */
    hint?: string;
    fix?: string;
    problems: ErrorProblem[];
    problemsNotShown?: number;
    example?: string;
    setting?: { name: string; value?: string };
    docs?: string;
    correlationId?: string;
    /** The whole text the server sent, when it says more than `message`. */
    details?: string;
}

/** A control-plane call that MockServer answered with a failure status. */
export class ServerError extends Error {
    readonly status: number;
    readonly kind?: string;
    readonly hint?: string;
    readonly fix?: string;
    readonly problems: ErrorProblem[];
    readonly problemsNotShown?: number;
    readonly example?: string;
    readonly setting?: { name: string; value?: string };
    readonly docs?: string;
    readonly correlationId?: string;
    readonly details?: string;
    readonly body: string;

    constructor(error: ServerErrorFields) {
        super(error.message);
        this.name = "ServerError";
        this.status = error.status;
        this.kind = error.kind;
        this.hint = error.hint;
        this.fix = error.fix;
        this.problems = error.problems;
        this.problemsNotShown = error.problemsNotShown;
        this.example = error.example;
        this.setting = error.setting;
        this.docs = error.docs;
        this.correlationId = error.correlationId;
        this.details = error.details;
        this.body = error.body;
    }
}

/** The response shape the extension's fetch adapters return. */
export interface ErrorResponse {
    status: number;
    text(): Promise<string>;
}

/** The server's error in a failed response. Reads the body; call it once per response. */
export async function serverError(res: ErrorResponse): Promise<ServerError> {
    let body = "";
    try {
        body = await res.text();
    } catch {
        // an unreadable body leaves only the status
    }
    return parseServerError(res.status, body);
}

/** The server's error for a response status and body that were already read. */
export function parseServerError(status: number, body: string): ServerError {
    const raw = body ?? "";
    const trimmed = raw.trim();
    const statusLine = `HTTP ${status}`;
    if (!trimmed) {
        return new ServerError({ status, body: raw, message: statusLine, problems: [] });
    }
    const json = parseObject(trimmed);
    if (json) {
        return fromJson(status, raw, json, statusLine);
    }
    return fromText(status, raw);
}

/**
 * True when the connected MockServer does not offer what was asked for: an endpoint it does not have,
 * a feature turned off, or one this deployment does not support. Read from the status and kind, never
 * from the text.
 */
export function isFeatureUnavailable(e: unknown): boolean {
    if (!(e instanceof ServerError)) {
        return false;
    }
    if (e.kind) {
        return UNAVAILABLE_KINDS.has(e.kind);
    }
    return e.status === 404 || e.status === 501;
}

const UNAVAILABLE_KINDS = new Set(["UNKNOWN_ENDPOINT", "FEATURE_DISABLED", "NOT_SUPPORTED"]);

/** Most problems a notification lists; the rest are counted and are in the detail. */
export const MAX_NOTIFICATION_PROBLEMS = 3;

/**
 * What a notification shows for any caught value. [text] is the server's message, its hint or fix,
 * and the first few problems; [detail] is the full text the server sent. [message] is the one line
 * alone. Only the labels ("Hint:", "Fix:", "and N more") are added; the server's words are unchanged.
 */
export function formatServerError(e: unknown): { text: string; detail: string; message: string } {
    if (!(e instanceof ServerError)) {
        const message = e instanceof Error ? e.message : typeof e === "string" ? e : String(e ?? "");
        return { text: message, detail: message, message };
    }
    const lines = [e.message];
    if (e.hint) {
        lines.push(`Hint: ${e.hint}`);
    }
    if (e.fix) {
        lines.push(`Fix: ${e.fix}`);
    }
    for (const problem of e.problems.slice(0, MAX_NOTIFICATION_PROBLEMS)) {
        lines.push(`- ${problem.headline}`);
        if (problem.hint) {
            lines.push(`  Hint: ${problem.hint}`);
        }
    }
    const more = Math.max(e.problems.length - MAX_NOTIFICATION_PROBLEMS, 0) + (e.problemsNotShown ?? 0);
    if (more > 0) {
        lines.push(`and ${more} more`);
    }
    return { text: lines.join("\n"), detail: e.details ?? e.message, message: e.message };
}

// C0 controls other than tab and newline, DEL, C1 controls, and the bidirectional formatting characters.
// eslint-disable-next-line no-control-regex
const HIDDEN_CHARACTERS = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/g;

/**
 * [text] with control and bidirectional characters shown as `\uXXXX`, as a 10.x server already escapes
 * them, so text from an older server cannot reorder or hide what is around it.
 */
export function visibleText(text: string): string {
    return text.replace(HIDDEN_CHARACTERS, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, "0")}`);
}

function parseObject(text: string): Record<string, unknown> | undefined {
    if (!text.startsWith("{")) {
        return undefined;
    }
    try {
        const parsed = JSON.parse(text) as unknown;
        return parsed && typeof parsed === "object" && !Array.isArray(parsed)
            ? (parsed as Record<string, unknown>)
            : undefined;
    } catch {
        return undefined;
    }
}

function str(value: unknown): string | undefined {
    return typeof value === "string" && value.trim() ? value : undefined;
}

function firstLine(text: string): string {
    for (const line of text.split("\n")) {
        if (line.trim()) {
            return line.trim();
        }
    }
    return text.trim();
}

function fromJson(status: number, body: string, json: Record<string, unknown>, statusLine: string): ServerError {
    const kind = str(json.kind);
    const houseMessage = str(json.message);
    if (kind && houseMessage) {
        const problems = Array.isArray(json.problems) ? json.problems.flatMap(toProblem) : [];
        const text = str(json.text) ?? body;
        const inMessage = problems.length === 1 && houseMessage.endsWith(problems[0].headline);
        const setting = json.setting as { name?: unknown; value?: unknown } | undefined;
        return new ServerError({
            status,
            body,
            kind,
            message: houseMessage,
            hint: inMessage ? problems[0].hint : undefined,
            problems: inMessage ? [] : problems,
            problemsNotShown: typeof json.problemsNotShown === "number" ? json.problemsNotShown : undefined,
            fix: str(json.fix),
            example: str(json.example),
            setting: setting && str(setting.name) ? { name: setting.name as string, value: str(setting.value) } : undefined,
            docs: str(json.docs),
            correlationId: str(json.correlationId),
            details: text.trim() !== houseMessage.trim() ? text : undefined,
        });
    }
    // An older `{ "error": "..." }`, `{ "error": { "message": "..." } }` or `{ "message": "..." }` envelope.
    const nested = json.error && typeof json.error === "object" ? (json.error as Record<string, unknown>) : undefined;
    const envelope = str(json.error) ?? str(nested?.message) ?? houseMessage;
    if (envelope) {
        const message = firstLine(envelope);
        return new ServerError({
            status,
            body,
            kind,
            message,
            hint: str(json.hint),
            fix: str(json.fix),
            problems: [],
            details: envelope.trim() !== message ? envelope : undefined,
        });
    }
    return new ServerError({ status, body, kind, message: statusLine, problems: [], details: body });
}

function toProblem(value: unknown): ErrorProblem[] {
    if (!value || typeof value !== "object") {
        return [];
    }
    const p = value as Record<string, unknown>;
    const message = str(p.message);
    if (!message) {
        return [];
    }
    const location = str(p.location);
    const branch = str(p.branch);
    return [
        {
            kind: str(p.kind),
            schemaType: str(p.schemaType),
            keyword: str(p.keyword),
            location,
            pointer: str(p.pointer),
            expected: str(p.expected),
            found: str(p.found),
            branch,
            message,
            hint: str(p.hint),
            headline: `${location ? `${location}: ` : ""}${message}${branch ? ` (${branch})` : ""}`,
        },
    ];
}

const KIND_LINE = /^kind: ([A-Z][A-Z0-9_]*)$/;
const DOCS_LINE = /^docs: (\S+)$/;
// An older server's schema errors list each problem as `- $.path: message`.
const LEGACY_PROBLEM_LINE = /^\s*-\s+(\$\S*?):\s+(.+)$/;

function fromText(status: number, body: string): ServerError {
    const lines = body.replace(/\r\n/g, "\n").replace(/\n+$/, "").split("\n");
    const last = lines.length - 1;
    const kindMatch = last >= 1 ? KIND_LINE.exec(lines[last - 1]) : null;
    const docsMatch = last >= 1 ? DOCS_LINE.exec(lines[last]) : null;
    if (kindMatch && docsMatch) {
        return fromHouseText(status, body, lines.slice(0, last - 1), kindMatch[1], docsMatch[1]);
    }
    const message = firstLine(body);
    const problems: ErrorProblem[] = [];
    for (const line of lines) {
        const match = LEGACY_PROBLEM_LINE.exec(line);
        if (match) {
            problems.push({ location: match[1], message: match[2], headline: `${match[1]}: ${match[2]}` });
        }
    }
    return new ServerError({
        status,
        body,
        message,
        problems,
        details: body.trim() !== message ? body : undefined,
    });
}

function fromHouseText(status: number, body: string, lines: string[], kind: string, docs: string): ServerError {
    const message = lines[0] ?? "";
    const problems: ErrorProblem[] = [];
    let hint: string | undefined;
    let fix: string | undefined;
    let problemsNotShown: number | undefined;
    let setting: { name: string; value?: string } | undefined;
    let correlationId: string | undefined;
    const example: string[] = [];
    let inExample = false;
    for (const line of lines.slice(1)) {
        if (inExample && line.startsWith("  ")) {
            example.push(line.substring(2));
            continue;
        }
        inExample = false;
        const notShown = /^ - and (\d+) more not shown$/.exec(line);
        if (notShown) {
            problemsNotShown = Number(notShown[1]);
        } else if (line.startsWith(" - ")) {
            const headline = line.substring(3);
            problems.push({ message: headline, headline });
        } else if (line.startsWith("   hint: ") && problems.length > 0) {
            problems[problems.length - 1].hint = line.substring(9);
        } else if (line.startsWith("  hint: ") && problems.length === 0) {
            hint = line.substring(8);
        } else if (line.startsWith("fix: ")) {
            fix = line.substring(5);
        } else if (line === "example:") {
            inExample = true;
        } else if (line.startsWith("setting: ")) {
            const [name, ...value] = line.substring(9).split("=");
            setting = { name, value: value.length > 0 ? value.join("=") : undefined };
        } else if (line.startsWith("correlation id: ")) {
            correlationId = line.substring(16);
        }
    }
    return new ServerError({
        status,
        body,
        kind,
        message,
        hint,
        fix,
        problems,
        problemsNotShown,
        example: example.length > 0 ? example.join("\n") : undefined,
        setting,
        docs,
        correlationId,
        details: body,
    });
}
