import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { useDebugMismatch } from '../hooks/useDebugMismatch';
import { useDashboardStore } from '../store';
import type { ConnectionParams } from '../hooks/useConnectionParams';
import { describeError, NETWORK_ERROR_MESSAGE } from '../lib/serverError';

const params: ConnectionParams = { host: 'localhost', port: '1080', secure: false };

function stubFetch(response: {
  status?: number;
  body?: string;
  text?: () => Promise<string>;
}) {
  const status = response.status ?? 200;
  return vi.fn(async () => ({
    status,
    ok: status >= 200 && status < 300,
    text: response.text ?? (async () => response.body ?? ''),
  }));
}

beforeEach(() => {
  useDashboardStore.setState({
    debugMismatchOpen: false,
    debugMismatchResult: null,
    debugMismatchLoading: false,
    debugMismatchError: null,
  });
});

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
});

describe('useDebugMismatch', () => {
  it('opens the dialog with the parsed result on a 2xx JSON response', async () => {
    vi.stubGlobal(
      'fetch',
      stubFetch({
        status: 200,
        body: JSON.stringify({ correlationId: 'abc', results: [] }),
      }),
    );

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: '/x' });
    });

    const state = useDashboardStore.getState();
    expect(state.debugMismatchError).toBeNull();
    expect(state.debugMismatchOpen).toBe(true);
    expect(state.debugMismatchResult?.correlationId).toBe('abc');
    // The original request is attached for "Create Expectation".
    expect(state.debugMismatchResult?.unmatchedRequest).toEqual({
      method: 'GET',
      path: '/x',
    });
  });

  it('reports the real status for a non-2xx response with an empty body (not a connection failure)', async () => {
    vi.stubGlobal('fetch', stubFetch({ status: 404, body: '' }));

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: '/x' });
    });

    const state = useDashboardStore.getState();
    // the server's answer, named by its status; not misreported as a connection failure
    expect(state.debugMismatchError).toMatchObject({ status: 404, message: 'HTTP 404' });
    expect(describeError(state.debugMismatchError).network).toBeUndefined();
    expect(state.debugMismatchOpen).toBe(true);
    expect(state.debugMismatchResult).toBeNull();
  });

  it('reports status and body for a non-2xx response with a non-JSON (HTML) body', async () => {
    vi.stubGlobal(
      'fetch',
      stubFetch({ status: 500, body: '<html><body>Internal Server Error</body></html>' }),
    );

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: '/x' });
    });

    const state = useDashboardStore.getState();
    expect(state.debugMismatchError).toMatchObject({ status: 500, message: '<html><body>Internal Server Error</body></html>' });
    expect(describeError(state.debugMismatchError).network).toBeUndefined();
  });

  it('surfaces a JSON {error} envelope on a non-2xx response', async () => {
    vi.stubGlobal(
      'fetch',
      stubFetch({ status: 400, body: JSON.stringify({ error: 'path must start with /' }) }),
    );

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: 'x' });
    });

    expect(useDashboardStore.getState().debugMismatchError).toMatchObject({ status: 400, message: 'path must start with /' });
  });

  it('reports a connection failure only when fetch itself rejects', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')));

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: '/x' });
    });

    expect(useDashboardStore.getState().debugMismatchError).toMatchObject({ message: NETWORK_ERROR_MESSAGE, network: true });
  });

  it('reports an unexpected-response error when a 2xx body is not valid JSON', async () => {
    vi.stubGlobal('fetch', stubFetch({ status: 200, body: 'not json' }));

    const { result } = renderHook(() => useDebugMismatch(params));
    await act(async () => {
      await result.current.debugMismatch({ method: 'GET', path: '/x' });
    });

    const state = useDashboardStore.getState();
    expect(state.debugMismatchError).toBe('Received an unexpected response from MockServer');
    expect(state.debugMismatchOpen).toBe(true);
    expect(state.debugMismatchResult).toBeNull();
  });
});
