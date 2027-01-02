/**
 * Client for MockServer's AsyncAPI broker-mocking control plane:
 *   PUT /mockserver/asyncapi       — load an AsyncAPI spec (JSON/YAML) or { spec, brokerConfig }.
 *   PUT /mockserver/asyncapi/http  — generate HTTP expectations from an AsyncAPI spec.
 *   GET /mockserver/asyncapi       — current status (loaded channels / operations).
 * All return 501 when the optional mockserver-async module is not on the server classpath.
 */
import { buildBaseUrl } from './mcpClient';
import type { ConnectionParams } from '../hooks/useConnectionParams';
import { ServerError, serverError, ensureOk } from './serverError';

/**
 * Raised on a 501, carrying the server's own explanation where there is one. The server knows how
 * to enable the module — which artifact, which version, where to mount it in a container — and the
 * dashboard shows that message rather than restating a shorter version of it here, which would go
 * stale the moment the server's advice changed.
 */
export class AsyncApiUnavailableError extends ServerError {}

/** The server's 501, or a fallback naming the missing module when a 501 came without a body. */
async function unavailableError(res: Response): Promise<AsyncApiUnavailableError> {
  const error = await serverError(res);
  const message = error.body.trim()
    ? error.message
    : 'AsyncAPI messaging module is not available — the server does not have mockserver-async on its classpath.';
  return new AsyncApiUnavailableError({ ...error, message, problems: error.problems, body: error.body });
}

async function ensureAvailable(res: Response): Promise<void> {
  if (res.status === 501) throw await unavailableError(res);
  await ensureOk(res);
}

async function jsonOrError(res: Response): Promise<Record<string, unknown>> {
  await ensureAvailable(res);
  return (await res.json().catch(() => ({}))) as Record<string, unknown>;
}

/** Load an AsyncAPI spec (raw JSON/YAML, or a { spec, brokerConfig } JSON object). */
export async function loadAsyncApi(params: ConnectionParams, specBody: string): Promise<Record<string, unknown>> {
  const res = await fetch(`${buildBaseUrl(params)}/mockserver/asyncapi`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: specBody,
  });
  return jsonOrError(res);
}

/**
 * Generate HTTP expectations from an AsyncAPI spec (sibling of {@link loadAsyncApi}). The server
 * translates the spec's channels/operations into HTTP expectations, registers them, and returns
 * the created expectations as a JSON array (201). Throws {@link AsyncApiUnavailableError} when the
 * module is absent (501), or the server's error on a 4xx.
 */
export async function generateHttpExpectations(params: ConnectionParams, specBody: string): Promise<unknown[]> {
  const res = await fetch(`${buildBaseUrl(params)}/mockserver/asyncapi/http`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: specBody,
  });
  await ensureAvailable(res);
  const body = (await res.json().catch(() => null)) as unknown;
  return Array.isArray(body) ? body : [];
}

/**
 * Current AsyncAPI broker-mock status. Throws {@link AsyncApiUnavailableError} when the module is
 * absent (501), as the sibling calls do — this is the call the dashboard makes on open, so it is
 * the one that decides which text a user sees, and returning a bare `null` here threw away the
 * server's explanation before anything could display it.
 */
export async function getAsyncApiStatus(params: ConnectionParams, signal?: AbortSignal): Promise<Record<string, unknown>> {
  const res = await fetch(`${buildBaseUrl(params)}/mockserver/asyncapi`, { signal });
  return jsonOrError(res);
}

export interface AsyncApiVerifyResult {
  /** true when the observed messages satisfy the verification (server returned 202). */
  verified: boolean;
  /** the server's failure message when not verified (empty when verified). */
  message: string;
}

/**
 * Verify observed broker messages against a verification request. The server returns 202 (verified,
 * empty body) or 406 (not verified, a plain-text failure message). Throws AsyncApiUnavailableError
 * when the module is absent (501).
 */
export async function verifyAsyncApi(params: ConnectionParams, body: string): Promise<AsyncApiVerifyResult> {
  const res = await fetch(`${buildBaseUrl(params)}/mockserver/asyncapi/verify`, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body,
  });
  if (res.status === 501) throw await unavailableError(res);
  if (res.status === 202) return { verified: true, message: '' };
  if (res.status === 406) return { verified: false, message: await res.text() };
  throw await serverError(res);
}
