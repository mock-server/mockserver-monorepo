/**
 * Reads a failed MockServer response into the server's own error, for the dashboard to lay out.
 *
 * A 10.x server answers with its error format (https://www.mock-server.com/mock_server/errors.html): JSON with
 * `message`, `kind`, `problems`, `fix`, `docs` and `text`, or the same error as text whose last lines are
 * `kind: <KIND>` and `docs: <url>`. An older server (9.x) answers with plain text or a `{ "error": ... }` envelope.
 * Every form keeps the server's words: nothing here rewords a message, it only finds the parts.
 */
import type { SchemaProblem } from './schemaProblems';

/** One problem the server listed. `headline` is the line as the server's text form shows it. */
export interface ErrorProblem extends Partial<SchemaProblem> {
  message: string;
  headline: string;
}

/** What the dashboard shows for any failure: a server error, a lost connection or a local mistake. */
export interface DisplayError {
  /** One line saying what is wrong, in the server's words when the server sent it. */
  message: string;
  status?: number;
  /** The server's error kind, such as `INVALID_EXPECTATION`; absent from an older server. */
  kind?: string;
  /** The hint for the one problem the message already names. */
  hint?: string;
  fix?: string;
  problems?: ErrorProblem[];
  problemsNotShown?: number;
  example?: string;
  /** For a document that could not be parsed, the line where reading stopped and a caret line under the position. */
  excerpt?: string;
  setting?: { name: string; value?: string };
  docs?: string;
  correlationId?: string;
  /** The whole text the server sent, when it says more than `message`. */
  details?: string;
  /** True when MockServer could not be reached at all. */
  network?: boolean;
}

/** Longest message shown; the rest is in the details. */
export const MAX_MESSAGE_LENGTH = 500;
/** Longest details text shown. */
export const MAX_DETAILS_LENGTH = 64 * 1024;

export const NETWORK_ERROR_MESSAGE = 'Couldn’t reach the MockServer — is it still running?';

/** A control-plane call that MockServer answered with a failure status. */
export class ServerError extends Error implements DisplayError {
  readonly status: number;
  readonly kind?: string;
  readonly hint?: string;
  readonly fix?: string;
  readonly problems: ErrorProblem[];
  readonly problemsNotShown?: number;
  readonly example?: string;
  readonly excerpt?: string;
  readonly setting?: { name: string; value?: string };
  readonly docs?: string;
  readonly correlationId?: string;
  readonly details?: string;
  /** The response body exactly as received. */
  readonly body: string;

  constructor(error: Omit<DisplayError, 'network'> & { status: number; body: string; problems: ErrorProblem[] }) {
    super(error.message);
    this.name = 'ServerError';
    this.status = error.status;
    this.kind = error.kind;
    this.hint = error.hint;
    this.fix = error.fix;
    this.problems = error.problems;
    this.problemsNotShown = error.problemsNotShown;
    this.example = error.example;
    this.excerpt = error.excerpt;
    this.setting = error.setting;
    this.docs = error.docs;
    this.correlationId = error.correlationId;
    this.details = error.details;
    this.body = error.body;
  }
}

/** The server's error in a failed response. Reads the body; call it once per response. */
export async function serverError(res: Response): Promise<ServerError> {
  return parseServerError(res.status, await readBody(res), res.statusText);
}

/** Throws the server's error unless the response succeeded. */
export async function ensureOk(res: Response): Promise<void> {
  if (!res.ok) throw await serverError(res);
}

/** The server's error for a response status and body that were already read. */
export function parseServerError(status: number, body: string, statusText?: string): ServerError {
  const raw = body ?? '';
  const trimmed = raw.trim();
  const statusLine = `HTTP ${status}${statusText ? ` ${statusText}` : ''}`;
  if (!trimmed) {
    return new ServerError({ status, body: raw, message: statusLine, problems: [] });
  }
  const json = parseObject(trimmed);
  if (json) return fromJson(status, raw, json, statusLine);
  return fromText(status, raw);
}

/**
 * What to show for any caught value: a {@link ServerError} as the server sent it, a fetch that never reached
 * MockServer, or any other error by its own message.
 */
export function describeError(e: unknown): DisplayError {
  if (e instanceof ServerError) return e;
  if (isDisplayError(e)) return e;
  const message = e instanceof Error ? e.message : typeof e === 'string' ? e : String(e ?? '');
  if (isNetworkError(message)) {
    return { message: NETWORK_ERROR_MESSAGE, details: message || undefined, network: true };
  }
  return { message: message || 'An unexpected error occurred.' };
}

/**
 * The message for any caught value, for a snackbar or other plain text, with control and bidirectional characters
 * shown as escapes. {@link ErrorAlert} escapes for itself, so pass it the caught value instead.
 */
export function errorMessage(e: unknown): string {
  return visibleText(describeError(e).message);
}

/**
 * True when the connected MockServer does not offer what was asked for: an endpoint it does not have, a feature
 * turned off, or one this deployment does not support. Read from the status and kind, never from the text.
 */
export function isFeatureUnavailable(e: unknown): boolean {
  const error = describeError(e);
  if (error.kind) return UNAVAILABLE_KINDS.has(error.kind);
  return error.status === 404 || error.status === 501;
}

const UNAVAILABLE_KINDS = new Set(['UNKNOWN_ENDPOINT', 'FEATURE_DISABLED', 'NOT_SUPPORTED']);

// C0 controls other than tab and newline, DEL, C1 controls, and the bidirectional formatting characters.
// eslint-disable-next-line no-control-regex
const HIDDEN_CHARACTERS = /[\u0000-\u0008\u000b-\u001f\u007f-\u009f\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069]/g;

/**
 * [text] with control and bidirectional characters shown as `\uXXXX`, as a 10.x server already escapes them, so
 * text from an older server cannot reorder or hide what is around it.
 */
export function visibleText(text: string): string {
  return text.replace(HIDDEN_CHARACTERS, (c) => `\\u${c.charCodeAt(0).toString(16).padStart(4, '0')}`);
}

/** [text] cut to [max] characters without splitting a surrogate pair. */
export function shorten(text: string, max: number): string {
  if (text.length <= max) return text;
  const end = /[\uD800-\uDBFF]/.test(text.charAt(max - 1)) ? max - 1 : max;
  return `${text.substring(0, end)}… (${text.length - end} more characters not shown)`;
}

async function readBody(res: Response): Promise<string> {
  try {
    if (typeof res.text === 'function') return await res.text();
    if (typeof (res as { json?: unknown }).json === 'function') return JSON.stringify(await res.json());
  } catch {
    // an unreadable body leaves only the status
  }
  return '';
}

function parseObject(text: string): Record<string, unknown> | undefined {
  if (!text.startsWith('{')) return undefined;
  try {
    const parsed = JSON.parse(text) as unknown;
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? (parsed as Record<string, unknown>) : undefined;
  } catch {
    return undefined;
  }
}

function str(value: unknown): string | undefined {
  return typeof value === 'string' && value.trim() ? value : undefined;
}

function firstLine(text: string): string {
  for (const line of text.split('\n')) {
    if (line.trim()) return line.trim();
  }
  return text.trim();
}

function fromJson(status: number, body: string, json: Record<string, unknown>, statusLine: string): ServerError {
  const kind = str(json.kind);
  const houseMessage = str(json.message);
  if (kind && houseMessage) {
    const problems = Array.isArray(json.problems) ? json.problems.flatMap(toProblem) : [];
    const text = str(json.text) ?? body;
    const only = problems.length === 1 ? problems[0] : undefined;
    const inMessage = !!only && houseMessage.endsWith(only.headline);
    const setting = json.setting as { name?: unknown; value?: unknown } | undefined;
    return new ServerError({
      status,
      body,
      kind,
      message: houseMessage,
      hint: inMessage ? only?.hint : undefined,
      problems: inMessage ? [] : problems,
      problemsNotShown: typeof json.problemsNotShown === 'number' ? json.problemsNotShown : undefined,
      fix: str(json.fix),
      example: str(json.example),
      excerpt: str(json.excerpt),
      setting: setting && str(setting.name) ? { name: setting.name as string, value: str(setting.value) } : undefined,
      docs: str(json.docs),
      correlationId: str(json.correlationId),
      details: text.trim() !== houseMessage.trim() ? text : undefined,
    });
  }
  // An older `{ "error": "..." }`, `{ "error": { "message": "..." } }` or `{ "message": "..." }` envelope.
  const nested = json.error && typeof json.error === 'object' ? (json.error as Record<string, unknown>) : undefined;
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
  if (!value || typeof value !== 'object') return [];
  const p = value as Record<string, unknown>;
  const message = str(p.message);
  if (!message) return [];
  const location = str(p.location);
  const branch = str(p.branch);
  return [
    {
      kind: str(p.kind),
      schemaType: p.schemaType as SchemaProblem['schemaType'],
      keyword: str(p.keyword),
      location,
      pointer: str(p.pointer),
      expected: str(p.expected),
      found: str(p.found),
      branch,
      message,
      hint: str(p.hint),
      headline: `${location ? `${location}: ` : ''}${message}${branch ? ` (${branch})` : ''}`,
    },
  ];
}

const KIND_LINE = /^kind: ([A-Z][A-Z0-9_]*)$/;
const DOCS_LINE = /^docs: (\S+)$/;
// An older server's schema errors list each problem as `- $.path: message`.
const LEGACY_PROBLEM_LINE = /^\s*-\s+(\$\S*?):\s+(.+)$/;

function fromText(status: number, body: string): ServerError {
  const lines = body.replace(/\r\n/g, '\n').replace(/\n+$/, '').split('\n');
  const last = lines.length - 1;
  const kindMatch = last >= 1 ? KIND_LINE.exec(lines[last - 1] ?? '') : null;
  const docsMatch = last >= 1 ? DOCS_LINE.exec(lines[last] ?? '') : null;
  if (kindMatch?.[1] && docsMatch?.[1]) {
    return fromHouseText(status, body, lines.slice(0, last - 1), kindMatch[1], docsMatch[1]);
  }

  const message = firstLine(body);
  const problems: ErrorProblem[] = [];
  for (const line of lines) {
    const match = LEGACY_PROBLEM_LINE.exec(line);
    if (match?.[1] && match[2]) problems.push({ location: match[1], message: match[2], headline: `${match[1]}: ${match[2]}` });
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
  const message = lines[0] ?? '';
  const problems: ErrorProblem[] = [];
  let hint: string | undefined;
  let fix: string | undefined;
  let problemsNotShown: number | undefined;
  let setting: { name: string; value?: string } | undefined;
  let correlationId: string | undefined;
  const example: string[] = [];
  const excerpt: string[] = [];
  let inExample = false;
  let inExcerpt = false;
  for (const line of lines.slice(1)) {
    if (inExample && line.startsWith('  ')) {
      example.push(line.substring(2));
      continue;
    }
    if (inExcerpt && line.startsWith('    ')) {
      excerpt.push(line.substring(4));
      continue;
    }
    inExample = false;
    inExcerpt = false;
    const notShown = /^ - and (\d+) more not shown$/.exec(line);
    if (notShown) {
      problemsNotShown = Number(notShown[1]);
    } else if (line.startsWith(' - ')) {
      const headline = line.substring(3);
      problems.push({ message: headline, headline });
    } else if (line.startsWith('   hint: ') && problems.length > 0) {
      const previous = problems[problems.length - 1];
      if (previous) previous.hint = line.substring(9);
    } else if (line.startsWith('  hint: ') && problems.length === 0) {
      hint = line.substring(8);
    } else if (line.startsWith('fix: ')) {
      fix = line.substring(5);
    } else if (line === 'example:') {
      inExample = true;
    } else if (line === 'excerpt:') {
      inExcerpt = true;
    } else if (line.startsWith('setting: ')) {
      const [name = '', ...value] = line.substring(9).split('=');
      setting = { name, value: value.length > 0 ? value.join('=') : undefined };
    } else if (line.startsWith('correlation id: ')) {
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
    example: example.length > 0 ? example.join('\n') : undefined,
    excerpt: excerpt.length > 0 ? excerpt.join('\n') : undefined,
    setting,
    docs,
    correlationId,
    details: body,
  });
}

function isDisplayError(e: unknown): e is DisplayError {
  return (
    !!e &&
    typeof e === 'object' &&
    !(e instanceof Error) &&
    typeof (e as DisplayError).message === 'string'
  );
}

/**
 * Fetch failures that never reached MockServer, matched on the message because browsers also throw `TypeError` for
 * ordinary bugs inside a fetch chain: Chrome "Failed to fetch", Safari "Load failed", Firefox "NetworkError when
 * attempting to fetch resource", and connection refusals.
 */
function isNetworkError(message: string): boolean {
  const lower = message.toLowerCase();
  return (
    /failed to fetch|load failed|networkerror/i.test(message) ||
    lower.includes('network error') ||
    lower.includes('econnrefused') ||
    lower.includes('connection refused')
  );
}
