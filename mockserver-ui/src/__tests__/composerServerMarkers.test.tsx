/**
 * A rejected register marks, in the Composer's body editors, each problem the server placed there with a pointer,
 * in the server's words, until the body is next edited or registered again.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ThemeProvider } from '@mui/material/styles';
import { buildTheme } from '../theme';
import ComposerView from '../components/ComposerView';
import { useDashboardStore } from '../store';

vi.mock('../lib/mcpClient', () => ({
  buildBaseUrl: () => 'http://127.0.0.1:1080',
  callMcpTool: vi.fn().mockResolvedValue({ ok: true, result: { tools: [], count: 0 } }),
}));

vi.mock('../lib/conversationCodegen', () => ({
  listConversationScenarios: () => [],
}));

const params = { host: '127.0.0.1', port: '1080', secure: false };

const rejected = {
  error: 'incorrect expectation json format: 2 errors',
  message: 'incorrect expectation json format: 2 errors',
  kind: 'INVALID_EXPECTATION',
  problems: [
    { kind: 'TYPE', location: '$.httpResponse.body', pointer: '/httpResponse/body', message: 'expected a string, found {', hint: 'quote the \u202ebody' },
    { kind: 'NOT_ALLOWED', location: '$.httpRequest.paht', pointer: '/httpRequest/paht', message: 'field is not allowed' },
  ],
  text: 'incorrect expectation json format: 2 errors\n - $.httpResponse.body: expected a string, found {\n - $.httpRequest.paht: field is not allowed\nkind: INVALID_EXPECTATION\ndocs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION',
};

function respondToRegister(status: number, body: string) {
  return vi.spyOn(globalThis, 'fetch').mockImplementation((input) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
    if (url.endsWith('/mockserver/expectation')) return Promise.resolve(new Response(body, { status }));
    return Promise.resolve(new Response('[]', { status: 200 }));
  });
}

function renderComposer() {
  return render(
    <ThemeProvider theme={buildTheme('light')}>
      <ComposerView connectionParams={params} />
    </ThemeProvider>,
  );
}

describe('ComposerView server problem markers', () => {
  beforeEach(() => {
    useDashboardStore.setState({ activeExpectations: [], pendingEditExpectation: null, view: 'composer' });
    try { globalThis.sessionStorage?.clear(); } catch { /* noop */ }
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('asks for the JSON error form and marks the problem in the response body editor until the next edit', async () => {
    const user = userEvent.setup({ delay: null });
    const fetchSpy = respondToRegister(400, JSON.stringify(rejected));
    renderComposer();
    await user.type(screen.getByLabelText('Path'), '/orders');
    const body = await screen.findByTestId('monaco-textarea');
    fireEvent.change(body, { target: { value: '{"ok":true}' } });
    await user.click(screen.getByRole('button', { name: /Register mock/ }));

    expect(await screen.findByTestId('register-error')).toBeInTheDocument();
    const marker = await screen.findByTestId('json-editor-errors');
    // the server's message and hint, verbatim, with the bidi character escaped
    expect(marker.textContent).toBe('Line 1: expected a string, found {\nHint: quote the \\u202ebody');

    const register = fetchSpy.mock.calls.find(([input]) => String(input).endsWith('/mockserver/expectation'));
    expect((register?.[1]?.headers as Record<string, string>).accept).toBe('application/json');

    fireEvent.change(screen.getByTestId('monaco-textarea'), { target: { value: '{"ok":false}' } });
    await waitFor(() => expect(screen.queryByTestId('json-editor-errors')).not.toBeInTheDocument());
    // the error itself stays until the next register
    expect(screen.getByTestId('register-error')).toBeInTheDocument();
  });

  it('clears the markers when the next register succeeds', async () => {
    const user = userEvent.setup({ delay: null });
    const fetchSpy = respondToRegister(400, JSON.stringify(rejected));
    renderComposer();
    await user.type(screen.getByLabelText('Path'), '/orders');
    fireEvent.change(await screen.findByTestId('monaco-textarea'), { target: { value: '{"ok":true}' } });
    await user.click(screen.getByRole('button', { name: /Register mock/ }));
    expect(await screen.findByTestId('json-editor-errors')).toBeInTheDocument();

    fetchSpy.mockRestore();
    respondToRegister(201, '[]');
    await user.click(screen.getByRole('button', { name: /Register mock/ }));
    expect(await screen.findByTestId('register-success')).toBeInTheDocument();
    expect(screen.queryByTestId('json-editor-errors')).not.toBeInTheDocument();
  });

  it('marks nothing for the text form of an older server', async () => {
    const user = userEvent.setup({ delay: null });
    respondToRegister(400, rejected.text);
    renderComposer();
    await user.type(screen.getByLabelText('Path'), '/orders');
    fireEvent.change(await screen.findByTestId('monaco-textarea'), { target: { value: '{"ok":true}' } });
    await user.click(screen.getByRole('button', { name: /Register mock/ }));
    expect(await screen.findByTestId('register-error')).toBeInTheDocument();
    expect(screen.queryByTestId('json-editor-errors')).not.toBeInTheDocument();
  });
});
