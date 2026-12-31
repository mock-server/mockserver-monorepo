// Masks the values of credential-named headers in free text, such as a MockServer error
// body echoing an expectation. One linear pass with a step budget and no regular
// expressions or recursion, so a long or malformed value cannot overflow the stack.
// Keep in step with mockserver-jetbrains CredentialMask.kt.

export const REDACTED = "***REDACTED***";

// The server's default credential-named headers (FixtureRedactor.DEFAULT_SENSITIVE_HEADERS).
const SENSITIVE_NAMES = ["authorization", "proxy-authorization", "x-api-key", "api-key", "cookie", "set-cookie"];

const END = "";

// A verify failure's diff section quotes recorded header and cookie values without their names.
const DIFF_START = "closest match diff:";
const DIFF_END = "verification summary:";
export const DIFF_WITHHELD = "closest match diff: not shown here, because it can quote credentials; see the MockServer dashboard\n\n";
export const MATCH_FAILURE_WITHHELD = "(a match failure is not shown here, because it can quote credentials)";

/** [text] without verify diff sections, and with any other match-failure line replaced, since neither can be masked by name. */
export function withoutMatchDiffs(text: string): string {
    let out = "";
    let from = 0;
    // The summary is the body's last section, so its last line-start marker ends the diff even if a value quotes it.
    const summary = text.lastIndexOf("\n" + DIFF_END);
    for (let start = text.indexOf(DIFF_START); start >= 0; start = text.indexOf(DIFF_START, from)) {
        out += text.slice(from, start) + DIFF_WITHHELD;
        from = summary > start ? summary + 1 : text.length;
    }
    out += text.slice(from);
    return out
        .split("\n")
        .map((line) => (line.includes("match failed") ? MATCH_FAILURE_WITHHELD : line))
        .join("\n");
}

/**
 * [text] with the value after each credential-named header masked. Handles JSON maps
 * (`"Authorization": [...]` or `"…"`), MockServer `{"name": …, "values": [...]}` entries in
 * either key order, the whole value of a `"cookies"` key (MockServer repeats each Cookie and
 * Set-Cookie value there), the same JSON escaped inside a JSON string, and `Name: value` text,
 * masked to the end of its line or the enclosing string. A verify failure's closest-match diff,
 * and any other match-failure line, is withheld. Throws only if the step budget runs out.
 */
export function maskCredentialHeaders(original: string): string {
    const text = withoutMatchDiffs(original);
    const n = text.length;
    let steps = 0;
    const budget = 20 * n + 1000;

    // The character at [k] when the text is read [level] JSON-string levels deep, and where the next one starts.
    // At level 1 an unescaped `"` ends the enclosing string, and reads as END.
    function read(k: number, level: number): [string, number] {
        if (++steps > budget) {
            throw new Error("credential masking step budget exceeded");
        }
        if (k >= n) {
            return [END, n];
        }
        if (level === 1) {
            if (text[k] === "\\" && k + 1 < n) {
                return [text[k + 1], k + 2];
            }
            if (text[k] === '"') {
                return [END, k];
            }
        }
        return [text[k], k + 1];
    }

    function skipSpace(k: number, level: number): number {
        for (;;) {
            const [c, next] = read(k, level);
            if (c !== " " && c !== "\t" && c !== "\r" && c !== "\n") {
                return k;
            }
            k = next;
        }
    }

    // [k] is at an opening quote; returns the index after the closing quote (or where the text ends).
    function stringEnd(k: number, level: number): number {
        let p = read(k, level)[1];
        let escaped = false;
        for (;;) {
            const [c, next] = read(p, level);
            if (c === END) {
                return p;
            }
            if (escaped) {
                escaped = false;
            } else if (c === "\\") {
                escaped = true;
            } else if (c === '"') {
                return next;
            }
            p = next;
        }
    }

    function valueEnd(k: number, level: number): number {
        const [first, afterFirst] = read(k, level);
        if (first === '"') {
            return stringEnd(k, level);
        }
        if (first === "[" || first === "{") {
            let depth = 1;
            let p = afterFirst;
            for (;;) {
                const [c, next] = read(p, level);
                if (c === END) {
                    return p;
                }
                if (c === '"') {
                    p = stringEnd(p, level);
                    continue;
                }
                if (c === "[" || c === "{") {
                    depth++;
                } else if ((c === "]" || c === "}") && --depth === 0) {
                    return next;
                }
                p = next;
            }
        }
        let p = k;
        for (;;) {
            const [c, next] = read(p, level);
            if (c === END || c === "," || c === "}" || c === "]" || c === "\r" || c === "\n") {
                return p;
            }
            p = next;
        }
    }

    // The decoded JSON string starting at [k] and the index after it, or undefined if none starts there.
    function quoted(k: number, level: number): [string, number] | undefined {
        if (read(k, level)[0] !== '"') {
            return undefined;
        }
        const end = stringEnd(k, level);
        let value = "";
        for (let p = read(k, level)[1]; p < end;) {
            const [c, next] = read(p, level);
            value += c;
            p = next;
        }
        return [value.slice(0, -1), end];
    }

    // After `key` and optional space, expects `:` and returns where the value starts.
    function afterColon(k: number, level: number): number | undefined {
        k = skipSpace(k, level);
        const [c, next] = read(k, level);
        return c === ":" ? skipSpace(next, level) : undefined;
    }

    function closesString(k: number): boolean {
        while (text[k] === " " || text[k] === "\t") {
            k++;
        }
        return k >= n || ",}]\r\n".includes(text[k]) || (text[k] === "\\" && (text[k + 1] === "n" || text[k + 1] === "r"));
    }

    function isNameChar(c: string | undefined): boolean {
        return c !== undefined && /[A-Za-z0-9_-]/.test(c);
    }

    function sensitiveNameAt(i: number): string | undefined {
        if (i > 0 && isNameChar(text[i - 1])) {
            return undefined;
        }
        return SENSITIVE_NAMES.find(
            (name) => text.slice(i, i + name.length).toLowerCase() === name && !isNameChar(text[i + name.length])
        );
    }

    // A credential name ends just before [j]: returns the [start, end) of its value, if any.
    function valueAfterName(j: number): [number, number] | undefined {
        let level = -1;
        if (text.startsWith('\\"', j)) {
            level = 1;
            j += 2;
        } else if (text[j] === '"') {
            level = 0;
            j += 1;
        }
        if (level < 0) {
            // `Name: value` text, masked to the end of the line or the enclosing string.
            let k = j;
            while (text[k] === " " || text[k] === "\t") {
                k++;
            }
            if (text[k] !== ":") {
                return undefined;
            }
            k++;
            while (text[k] === " " || text[k] === "\t") {
                k++;
            }
            // A `"` ends the value only if no quoted part of the value is open and it is followed
            // by what follows a JSON string (`,` `}` `]` or a line end); `pref="dark"` is masked on.
            let end = k;
            let open = false;
            for (; end < n; end++) {
                const c = text[end];
                if (c === "\r" || c === "\n" || (c === "\\" && (text[end + 1] === "n" || text[end + 1] === "r"))) {
                    break;
                }
                if (c === '"') {
                    if (!open && closesString(end + 1)) {
                        break;
                    }
                    open = !open;
                }
            }
            return end > k ? [k, end] : undefined;
        }
        const start = afterColon(j, level);
        if (start !== undefined) {
            return [start, valueEnd(start, level)];
        }
        // `"name": "Authorization", "values": [...]`
        let k = skipSpace(j, level);
        const [comma, afterComma] = read(k, level);
        if (comma !== ",") {
            return undefined;
        }
        const key = quoted(skipSpace(afterComma, level), level);
        if (!key || key[0] !== "values") {
            return undefined;
        }
        const valuesStart = afterColon(key[1], level);
        return valuesStart === undefined ? undefined : [valuesStart, valueEnd(valuesStart, level)];
    }

    // At [i], the value of a `"cookies"` key, or `"values": [...], "name": "Authorization"`: the [start, end) to mask.
    function maskedKeyAt(i: number): [number, number] | undefined {
        const key = ["cookies", "values"].find((k) => text.startsWith(`"${k}"`, i) || text.startsWith(`\\"${k}\\"`, i));
        if (key === undefined) {
            return undefined;
        }
        const level = text[i] === "\\" ? 1 : 0;
        const start = afterColon(i + key.length + (level === 1 ? 4 : 2), level);
        if (start === undefined) {
            return undefined;
        }
        const end = valueEnd(start, level);
        // A values array cut off by the end of the text or its string may be a credential's, so it is masked too.
        if (key === "cookies" || (text[start] === "[" && text[end - 1] !== "]")) {
            return [start, end];
        }
        const [comma, afterComma] = read(skipSpace(end, level), level);
        if (comma !== ",") {
            return undefined;
        }
        const nameKey = quoted(skipSpace(afterComma, level), level);
        const nameStart = nameKey && nameKey[0] === "name" ? afterColon(nameKey[1], level) : undefined;
        const name = nameStart === undefined ? undefined : quoted(nameStart, level);
        return name && SENSITIVE_NAMES.includes(name[0].replace(/^[!?]+/, "").toLowerCase()) ? [start, end] : undefined;
    }

    let out = "";
    let copied = 0;
    let i = 0;
    while (i < n) {
        const name = sensitiveNameAt(i);
        const value = name ? valueAfterName(i + name.length) : maskedKeyAt(i);
        if (value) {
            out += text.slice(copied, value[0]) + REDACTED;
            copied = value[1];
            i = Math.max(value[1], i + 1);
        } else {
            i += name ? name.length : 1;
        }
    }
    return out + text.slice(copied);
}
