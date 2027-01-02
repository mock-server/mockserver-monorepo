/**
 * Client for MockServer's WASM custom rule module endpoints
 * (`/mockserver/wasm/modules`). Upload, list, delete, and dry-run-test WASM modules.
 */
import { buildBaseUrl } from './mcpClient';
import type { ConnectionParams } from '../hooks/useConnectionParams';
import { serverError, ServerError, ensureOk } from './serverError';

function endpoint(params: ConnectionParams): string {
  return `${buildBaseUrl(params)}/mockserver/wasm/modules`;
}

/** A minimal sample request accepted by the WASM test endpoint. */
export interface WasmSampleRequest {
  method?: string;
  path?: string;
  headers?: Record<string, string | string[]>;
  queryStringParameters?: Record<string, string | string[]>;
  cookies?: Record<string, string>;
  body?: string;
}

/** The decision returned by POST /mockserver/wasm/test. */
export interface WasmTestResult {
  /** true when the module's match export accepted the sample request. */
  matched: boolean;
  /** the shaped response, when a candidate response was supplied and the module shapes it (ABI v3). */
  shaped?: unknown;
  [key: string]: unknown;
}

/**
 * Dry-run a loaded WASM module against a sample request via POST /mockserver/wasm/test,
 * returning the module's decision ({ matched, shaped? }) without a live expectation.
 * Throws the server's error on any non-2xx.
 */
export async function testWasmModule(
  params: ConnectionParams,
  moduleName: string,
  request: WasmSampleRequest,
): Promise<WasmTestResult> {
  const res = await fetch(`${buildBaseUrl(params)}/mockserver/wasm/test`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ moduleName, request }),
  });
  if (!res.ok) {
    throw await serverError(res);
  }
  return (await res.json()) as WasmTestResult;
}

/**
 * Thrown by {@link listWasmModules} when the server has WASM rules turned off (`wasmEnabled=false`, the default):
 * kind FEATURE_DISABLED, or from a server without error kinds a 403 naming the property. A 403 for any other reason
 * (control-plane authorization) is a plain {@link ServerError}.
 */
export class WasmDisabledError extends ServerError {}

/** List all loaded WASM module names. */
export async function listWasmModules(
  params: ConnectionParams,
  signal?: AbortSignal,
): Promise<string[]> {
  const res = await fetch(endpoint(params), { signal });
  if (!res.ok) {
    const error = await serverError(res);
    const disabled = error.kind ? error.kind === 'FEATURE_DISABLED' : error.status === 403 && error.body.includes('wasmEnabled');
    throw disabled ? new WasmDisabledError(error) : error;
  }
  const body = await res.json();
  return Array.isArray(body) ? body : [];
}

/** Upload a WASM module with the given name. */
export async function uploadWasmModule(
  params: ConnectionParams,
  name: string,
  fileBytes: ArrayBuffer,
): Promise<void> {
  const url = `${endpoint(params)}?name=${encodeURIComponent(name)}`;
  const res = await fetch(url, {
    method: 'PUT',
    headers: { 'Content-Type': 'application/octet-stream' },
    body: fileBytes,
  });
  await ensureOk(res);
}

/** Delete a WASM module by name. */
export async function deleteWasmModule(
  params: ConnectionParams,
  name: string,
): Promise<void> {
  const url = `${endpoint(params)}?name=${encodeURIComponent(name)}`;
  const res = await fetch(url, { method: 'DELETE' });
  await ensureOk(res);
}
