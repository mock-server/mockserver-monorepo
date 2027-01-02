// Places the problems of a rejected expectation load on the file they came from, as offsets a
// diagnostic can be built from. Kept free of the `vscode` API so it can be unit-tested directly.
// Keep in step with mockserver-ui `jsonPointerRange.ts`.

import { Node, parseTree } from "jsonc-parser";
import { ServerError, visibleText } from "./serverError";

/** Most problems placed, as the server lists at most 25. */
export const MAX_PLACED_PROBLEMS = 25;

/** Longest problem message or hint shown in one diagnostic. */
const MAX_PART_LENGTH = 500;

/** One problem the server placed with an RFC 6901 pointer, in its own words. */
export interface PointerProblem {
    pointer: string;
    message: string;
    hint?: string;
    kind?: string;
}

/** A problem placed in the file: UTF-16 offsets, `end` exclusive. */
export interface PlacedProblem {
    start: number;
    end: number;
    /** The server's problem message, then its hint, with control and bidirectional characters escaped. */
    message: string;
}

/**
 * The problems of a {@link ServerError} whose body is the JSON error form (the client sends
 * `Accept: application/json`), each with its pointer. Any other error, or a text body, has none.
 */
export function pointerProblems(e: unknown): PointerProblem[] {
    if (!(e instanceof ServerError)) {
        return [];
    }
    const body = e.body.trim();
    if (!body.startsWith("{")) {
        return [];
    }
    let json: unknown;
    try {
        json = JSON.parse(body);
    } catch {
        return [];
    }
    const problems = (json as { problems?: unknown } | null)?.problems;
    if (!Array.isArray(problems)) {
        return [];
    }
    const placed: PointerProblem[] = [];
    for (const value of problems) {
        if (placed.length >= MAX_PLACED_PROBLEMS) {
            break;
        }
        if (!value || typeof value !== "object") {
            continue;
        }
        const p = value as Record<string, unknown>;
        if (typeof p.pointer !== "string" || typeof p.message !== "string" || !p.message.trim()) {
            continue;
        }
        placed.push({
            pointer: p.pointer,
            message: p.message,
            hint: typeof p.hint === "string" && p.hint.trim() ? p.hint : undefined,
            kind: typeof p.kind === "string" ? p.kind : undefined,
        });
    }
    return placed;
}

/**
 * Each problem placed on [text], the file that was loaded. The client sends a single expectation as a
 * one-entry array, so for a file that is not an array the leading `/0` of each pointer is dropped. A
 * member is marked at its key (a field that is not allowed, or an object or array value) or its
 * scalar value; a pointer that does not resolve, at its nearest existing ancestor; the root, at the
 * first character of the document. Linear in the size of [text].
 */
export function placeProblems(text: string, problems: readonly PointerProblem[]): PlacedProblem[] {
    const shown = problems.slice(0, MAX_PLACED_PROBLEMS);
    if (shown.length === 0) {
        return [];
    }
    const root = parseTree(text, [], { allowTrailingComma: true, disallowComments: false });
    const members = new Map<Node, Map<string, Node>>();
    return shown.map((problem) => {
        const pointer = root?.type === "array" ? problem.pointer : withoutSingleEntry(problem.pointer);
        const range = pointerRange(root, pointer, problem.kind === "NOT_ALLOWED", text, members);
        return { ...range, message: diagnosticMessage(problem) };
    });
}

/** The text of a diagnostic for [problem]: its message, then its hint, in the server's words. */
export function diagnosticMessage(problem: PointerProblem): string {
    const message = visibleText(cut(problem.message));
    return problem.hint ? `${message}\nHint: ${visibleText(cut(problem.hint))}` : message;
}

/** The tokens of an RFC 6901 pointer, or undefined when it is not one. */
export function pointerTokens(pointer: string): string[] | undefined {
    if (pointer === "") {
        return [];
    }
    if (!pointer.startsWith("/")) {
        return undefined;
    }
    return pointer
        .substring(1)
        .split("/")
        .map((token) => token.replace(/~1/g, "/").replace(/~0/g, "~"));
}

function withoutSingleEntry(pointer: string): string {
    if (pointer === "/0") {
        return "";
    }
    return pointer.startsWith("/0/") ? pointer.substring(2) : pointer;
}

function pointerRange(
    root: Node | undefined,
    pointer: string,
    markKey: boolean,
    text: string,
    members: Map<Node, Map<string, Node>>
): { start: number; end: number } {
    if (!root) {
        const start = firstNonSpace(text);
        return { start, end: Math.min(start + 1, text.length) };
    }
    let node: Node = root;
    // the property whose value is `node`, when `node` is an object member
    let property: Node | undefined;
    let resolved = true;
    for (const token of pointerTokens(pointer) ?? []) {
        let next: Node | undefined;
        let nextProperty: Node | undefined;
        if (node.type === "object") {
            nextProperty = memberMap(node, members).get(token);
            next = nextProperty?.children?.[1];
        } else if (node.type === "array" && /^(0|[1-9][0-9]*)$/.test(token)) {
            next = node.children?.[Number(token)];
        }
        if (!next) {
            resolved = false;
            break;
        }
        node = next;
        property = nextProperty;
    }
    const container = node.type === "object" || node.type === "array";
    if (property?.children?.[0] && (container || (markKey && resolved))) {
        const key = property.children[0];
        return { start: key.offset, end: key.offset + key.length };
    }
    if (container) {
        return { start: node.offset, end: Math.min(node.offset + 1, text.length) };
    }
    return { start: node.offset, end: node.offset + node.length };
}

// each object's members by key, built once per object; a later duplicate key wins, as the server reads it
function memberMap(object: Node, members: Map<Node, Map<string, Node>>): Map<string, Node> {
    let map = members.get(object);
    if (!map) {
        map = new Map();
        for (const property of object.children ?? []) {
            const key = property.children?.[0];
            if (key && typeof key.value === "string") {
                map.set(key.value, property);
            }
        }
        members.set(object, map);
    }
    return map;
}

function firstNonSpace(text: string): number {
    for (let i = 0; i < text.length; i++) {
        if (text.charCodeAt(i) > 32) {
            return i;
        }
    }
    return 0;
}

function cut(text: string): string {
    if (text.length <= MAX_PART_LENGTH) {
        return text;
    }
    const end = /[\uD800-\uDBFF]/.test(text.charAt(MAX_PART_LENGTH - 1)) ? MAX_PART_LENGTH - 1 : MAX_PART_LENGTH;
    return `${text.substring(0, end)}… (${text.length - end} more characters not shown)`;
}
