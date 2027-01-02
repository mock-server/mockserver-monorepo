/**
 * Places the problems a MockServer 400 lists on the JSON text they came from, so an editor can mark each one.
 *
 * The server's JSON error form gives every problem an RFC 6901 `pointer` (`/httpRequest/paht`). {@link resolvePointers}
 * finds each pointer in the text in one pass, without building the document: a member is marked at its key, an array
 * entry or a scalar at its value, and a pointer that does not resolve at its nearest existing ancestor. Duplicate keys
 * resolve to the last one, as the server's parser reads them. Only the text form of an older server has no pointer, so
 * its problems are not placed.
 */
import { ServerError, shorten, visibleText } from './serverError';

/** Most problems placed, as the server lists at most 25. */
export const MAX_PLACED_PROBLEMS = 25;

/** One problem the server placed with a JSON pointer, in its own words. */
export interface PointerProblem {
  /** RFC 6901 pointer into the JSON that was sent; `""` is the whole document. */
  pointer: string;
  message: string;
  hint?: string;
  /** The server's problem kind, such as `NOT_ALLOWED`. */
  kind?: string;
}

/** A range of the text, as UTF-16 offsets: `start` inclusive, `end` exclusive. */
export interface TextRange {
  start: number;
  end: number;
}

/** A marker for an editor: 1-based lines and columns, as Monaco counts them. */
export interface ProblemMarker {
  startLineNumber: number;
  startColumn: number;
  endLineNumber: number;
  endColumn: number;
  /** The server's problem message and hint, with control and bidirectional characters escaped. */
  message: string;
  /** Offsets of the same range, for a plain text area. */
  start: number;
  end: number;
}

/**
 * The problems the server placed with a pointer, from a {@link ServerError} whose body is the JSON error form. Any
 * other error, or a text body, has none.
 */
export function pointerProblems(e: unknown): PointerProblem[] {
  if (!(e instanceof ServerError)) return [];
  const body = e.body.trim();
  if (!body.startsWith('{')) return [];
  let json: unknown;
  try {
    json = JSON.parse(body);
  } catch {
    return [];
  }
  const problems = (json as { problems?: unknown } | null)?.problems;
  if (!Array.isArray(problems)) return [];
  const placed: PointerProblem[] = [];
  for (const value of problems) {
    if (placed.length >= MAX_PLACED_PROBLEMS) break;
    if (!value || typeof value !== 'object') continue;
    const p = value as Record<string, unknown>;
    if (typeof p.pointer !== 'string' || typeof p.message !== 'string' || !p.message.trim()) continue;
    placed.push({
      pointer: p.pointer,
      message: p.message,
      hint: typeof p.hint === 'string' && p.hint.trim() ? p.hint : undefined,
      kind: typeof p.kind === 'string' ? p.kind : undefined,
    });
  }
  return placed;
}

/**
 * The problems under `prefix` with pointers made relative to it, for an editor whose text is the value at `prefix`.
 * When `inner` is given and a pointer continues into it, the rest of that pointer is kept: the editor's text is the
 * value at `prefix + inner` (a JSON body matcher's `/json`). Any other problem under `prefix` marks the whole text.
 */
export function problemsUnder(
  problems: readonly PointerProblem[] | undefined,
  prefix: string,
  inner?: string,
): PointerProblem[] | undefined {
  if (!problems) return undefined;
  const under: PointerProblem[] = [];
  for (const problem of problems) {
    const rest = relative(problem.pointer, prefix);
    if (rest === undefined) continue;
    const innerRest = inner !== undefined ? relative(rest, inner) : undefined;
    under.push({ ...problem, pointer: innerRest ?? '' });
  }
  return under;
}

/**
 * Pointers into the single expectation a caller wrapped in an array before sending it: `/0/httpRequest` becomes
 * `/httpRequest`, as the user wrote no array.
 */
export function unwrapSingleEntry(problems: readonly PointerProblem[]): PointerProblem[] {
  return problems.map((problem) => ({ ...problem, pointer: relative(problem.pointer, '/0') ?? problem.pointer }));
}

/** The text of a marker for `problem`: its message, then its hint, in the server's words. */
export function markerMessage(problem: PointerProblem): string {
  const message = visibleText(shorten(problem.message, 500));
  return problem.hint ? `${message}\nHint: ${visibleText(shorten(problem.hint, 500))}` : message;
}

/** A marker for each problem (at most {@link MAX_PLACED_PROBLEMS}), placed on `text`. */
export function problemMarkers(text: string, problems: readonly PointerProblem[]): ProblemMarker[] {
  const shown = problems.slice(0, MAX_PLACED_PROBLEMS);
  if (shown.length === 0) return [];
  const ranges = resolvePointers(text, shown.map((p) => p.pointer), shown.map((p) => p.kind === 'NOT_ALLOWED'));
  const lines = lineStarts(text);
  return shown.map((problem, i) => {
    const range = ranges[i] ?? { start: 0, end: 0 };
    const from = position(lines, range.start);
    const to = position(lines, Math.max(range.end, range.start));
    return {
      startLineNumber: from.line,
      startColumn: from.column,
      endLineNumber: to.line,
      // an empty range still needs one column to show
      endColumn: range.end > range.start ? to.column : from.column + 1,
      message: markerMessage(problem),
      start: range.start,
      end: range.end,
    };
  });
}

interface Node {
  children: Map<string, Node>;
  parent: Node | null;
  /** Bumped each time this node's member or entry is seen again, so a later duplicate hides the earlier one. */
  generation: number;
  parentGeneration: number;
  seen: boolean;
  keyStart: number;
  keyEnd: number;
  valueStart: number;
  valueEnd: number;
  container: boolean;
  /** True for an array entry, which has no key. */
  entry: boolean;
}

function node(parent: Node | null): Node {
  return {
    children: new Map(),
    parent,
    generation: 0,
    parentGeneration: 0,
    seen: false,
    keyStart: -1,
    keyEnd: -1,
    valueStart: -1,
    valueEnd: -1,
    container: false,
    entry: false,
  };
}

/** The tokens of an RFC 6901 pointer, or undefined when it is not one. */
export function pointerTokens(pointer: string): string[] | undefined {
  if (pointer === '') return [];
  if (!pointer.startsWith('/')) return undefined;
  return pointer
    .substring(1)
    .split('/')
    .map((token) => token.replace(/~1/g, '/').replace(/~0/g, '~'));
}

/**
 * The range each pointer names in `text`. One pass over the text, whatever the number of pointers; a pointer that
 * does not resolve names its nearest existing ancestor, and the root names the first character of the document.
 * `markKey[i]` marks a member's key even when its value is a scalar (a field that is not allowed).
 */
export function resolvePointers(text: string, pointers: readonly string[], markKey: readonly boolean[] = []): TextRange[] {
  const root = node(null);
  root.seen = true;
  root.generation = 1;
  const paths: Node[][] = pointers.map((pointer) => {
    const path: Node[] = [root];
    for (const token of pointerTokens(pointer) ?? []) {
      const parent = path[path.length - 1] as Node;
      let child = parent.children.get(token);
      if (!child) {
        child = node(parent);
        parent.children.set(token, child);
      }
      path.push(child);
    }
    return path;
  });
  scan(text, root);
  return paths.map((path, i) => {
    let found: Node = root;
    for (let depth = 1; depth < path.length; depth++) {
      const candidate = path[depth] as Node;
      const parent = path[depth - 1] as Node;
      if (!candidate.seen || candidate.parentGeneration !== parent.generation) break;
      found = candidate;
    }
    return rangeOf(found, root, text, markKey[i] === true && found === path[path.length - 1]);
  });
}

function rangeOf(found: Node, root: Node, text: string, key: boolean): TextRange {
  if (found === root || (found.valueStart < 0 && (found.entry || found.keyStart < 0))) {
    const start = root.valueStart >= 0 ? root.valueStart : firstNonSpace(text);
    return { start, end: Math.min(start + 1, text.length) };
  }
  if (!found.entry && (key || found.container || found.valueEnd < 0)) {
    return { start: found.keyStart, end: found.keyEnd };
  }
  if (found.container || found.valueEnd < 0) {
    return { start: found.valueStart, end: Math.min(found.valueStart + 1, text.length) };
  }
  return { start: found.valueStart, end: found.valueEnd };
}

function firstNonSpace(text: string): number {
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) > 32) return i;
  }
  return 0;
}

interface Frame {
  array: boolean;
  node: Node | null;
  index: number;
}

/**
 * Reads `text` as JSON, recording where each node of the pointer tree appears. Iterative, so deep nesting cannot
 * overflow the stack; comments and trailing commas are skipped; it stops at the first thing that is not JSON, keeping
 * what it found.
 */
function scan(text: string, root: Node): void {
  const length = text.length;
  let pos = 0;
  let generation = 1;
  const stack: Frame[] = [];

  const skipSpace = (): void => {
    while (pos < length) {
      const c = text.charCodeAt(pos);
      if (c === 32 || c === 9 || c === 10 || c === 13) {
        pos++;
      } else if (c === 47 && text.charCodeAt(pos + 1) === 47) {
        while (pos < length && text.charCodeAt(pos) !== 10) pos++;
      } else if (c === 47 && text.charCodeAt(pos + 1) === 42) {
        const end = text.indexOf('*/', pos + 2);
        pos = end < 0 ? length : end + 2;
      } else {
        return;
      }
    }
  };

  // the end of the string starting at `pos`, just past its closing quote, or -1
  const stringEnd = (from: number): number => {
    let i = from + 1;
    while (i < length) {
      const c = text.charCodeAt(i);
      if (c === 92) {
        i += 2;
      } else if (c === 34) {
        return i + 1;
      } else {
        i++;
      }
    }
    return -1;
  };

  const decodeKey = (start: number, end: number): string => {
    const raw = text.substring(start, end);
    if (!raw.includes('\\')) return raw.substring(1, raw.length - 1);
    try {
      return JSON.parse(raw) as string;
    } catch {
      return raw.substring(1, raw.length - 1);
    }
  };

  // the value at `pos` begins for `target`; returns false when the text stops being JSON
  const beginValue = (target: Node | null): boolean => {
    skipSpace();
    if (pos >= length) return false;
    const c = text.charCodeAt(pos);
    if (target) target.valueStart = pos;
    if (c === 123 || c === 91) {
      if (target) target.container = true;
      stack.push({ array: c === 91, node: target, index: 0 });
      pos++;
      return true;
    }
    if (c === 34) {
      const end = stringEnd(pos);
      if (end < 0) return false;
      pos = end;
    } else {
      const start = pos;
      while (pos < length) {
        const d = text.charCodeAt(pos);
        if (d === 44 || d === 93 || d === 125 || d === 32 || d === 9 || d === 10 || d === 13 || d === 47) break;
        pos++;
      }
      if (pos === start) return false;
    }
    if (target) target.valueEnd = pos;
    return true;
  };

  const seen = (child: Node, parent: Node): void => {
    child.seen = true;
    child.generation = ++generation;
    child.parentGeneration = parent.generation;
    child.container = false;
    child.valueStart = -1;
    child.valueEnd = -1;
  };

  if (!beginValue(root)) return;
  // after each value: close containers, or move to the next member or entry
  let afterOpen = stack.length > 0;
  while (stack.length > 0) {
    const frame = stack[stack.length - 1] as Frame;
    skipSpace();
    if (pos >= length) return;
    const c = text.charCodeAt(pos);
    const close = frame.array ? 93 : 125;
    if (c === close) {
      pos++;
      stack.pop();
      if (frame.node) frame.node.valueEnd = pos;
      afterOpen = false;
      continue;
    }
    if (!afterOpen) {
      if (c !== 44) return;
      pos++;
      skipSpace();
      // a trailing comma
      if (text.charCodeAt(pos) === close) continue;
    }
    afterOpen = false;
    if (frame.array) {
      const child = frame.node?.children.get(String(frame.index)) ?? null;
      frame.index++;
      if (child && frame.node) {
        seen(child, frame.node);
        child.entry = true;
      }
      if (!beginValue(child)) return;
    } else {
      if (text.charCodeAt(pos) !== 34) return;
      const keyStart = pos;
      const keyEnd = stringEnd(pos);
      if (keyEnd < 0) return;
      pos = keyEnd;
      const child = frame.node && frame.node.children.size > 0 ? frame.node.children.get(decodeKey(keyStart, keyEnd)) ?? null : null;
      if (child && frame.node) {
        seen(child, frame.node);
        child.keyStart = keyStart;
        child.keyEnd = keyEnd;
      }
      skipSpace();
      if (text.charCodeAt(pos) !== 58) return;
      pos++;
      if (!beginValue(child)) return;
    }
    if (stack[stack.length - 1] !== frame) afterOpen = true;
  }
}

function relative(pointer: string, prefix: string): string | undefined {
  if (pointer === prefix) return '';
  return pointer.startsWith(`${prefix}/`) ? pointer.substring(prefix.length) : undefined;
}

function lineStarts(text: string): number[] {
  const starts = [0];
  for (let i = 0; i < text.length; i++) {
    const c = text.charCodeAt(i);
    if (c === 10 || (c === 13 && text.charCodeAt(i + 1) !== 10)) starts.push(i + 1);
  }
  return starts;
}

function position(starts: readonly number[], offset: number): { line: number; column: number } {
  let low = 0;
  let high = starts.length - 1;
  while (low < high) {
    const mid = (low + high + 1) >> 1;
    if ((starts[mid] as number) <= offset) low = mid;
    else high = mid - 1;
  }
  return { line: low + 1, column: offset - (starts[low] as number) + 1 };
}
