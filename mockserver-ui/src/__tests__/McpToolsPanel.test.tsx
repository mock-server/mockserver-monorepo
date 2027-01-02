import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import { ThemeProvider } from '@mui/material/styles';
import { buildTheme } from '../theme';
import McpToolsPanel from '../components/McpToolsPanel';

vi.mock('../lib/mcpClient', () => ({
  buildBaseUrl: () => 'http://127.0.0.1:1080',
  callMcpTool: vi.fn(),
}));

import { callMcpTool } from '../lib/mcpClient';
import { parseServerError } from '../lib/serverError';

const params = { host: '127.0.0.1', port: '1080', secure: false };

function renderPanel() {
  return render(
    <ThemeProvider theme={buildTheme('dark')}>
      <McpToolsPanel connectionParams={params} />
    </ThemeProvider>,
  );
}

describe('McpToolsPanel', () => {
  beforeEach(() => {
    vi.mocked(callMcpTool).mockReset();
  });

  it('renders the generated tools', async () => {
    vi.mocked(callMcpTool).mockResolvedValue({
      ok: true,
      result: {
        tools: [
          {
            name: 'get_users',
            description: 'Mock for GET /users',
            _mockserver: { method: 'GET', path: '/users' },
          },
        ],
        count: 1,
      },
    });
    renderPanel();
    await waitFor(() => expect(screen.getByText('get_users')).toBeInTheDocument());
    expect(screen.getByText('Mock for GET /users')).toBeInTheDocument();
  });

  it('shows an empty state when there are no tools', async () => {
    vi.mocked(callMcpTool).mockResolvedValue({ ok: true, result: { tools: [], count: 0 } });
    renderPanel();
    await waitFor(() => expect(screen.getByText(/No tools/i)).toBeInTheDocument());
  });

  it('shows an error when the tool call fails', async () => {
    vi.mocked(callMcpTool).mockResolvedValue({ ok: false, error: 'boom' });
    renderPanel();
    await waitFor(() => expect(screen.getByText('boom')).toBeInTheDocument());
  });

  it('shows a server error in the server words, with its status', async () => {
    vi.mocked(callMcpTool).mockRejectedValue(parseServerError(404, 'not found'));
    renderPanel();
    await waitFor(() => expect(screen.getByText('not found')).toBeInTheDocument());
    expect(screen.getByText('HTTP 404')).toBeInTheDocument();
  });

  it('humanizes a network failure (TypeError) into a reachability hint', async () => {
    vi.mocked(callMcpTool).mockRejectedValue(new TypeError('Failed to fetch'));
    renderPanel();
    await waitFor(() =>
      expect(screen.getByText(/Couldn.t reach the MockServer/i)).toBeInTheDocument(),
    );
  });

  it('auto-refreshes the tool list on an interval without a manual click', async () => {
    vi.useFakeTimers();
    try {
      vi.mocked(callMcpTool).mockResolvedValue({ ok: true, result: { tools: [], count: 0 } });
      renderPanel();

      await vi.waitFor(() => expect(callMcpTool).toHaveBeenCalledTimes(1));
      await vi.advanceTimersByTimeAsync(5000);
      await vi.waitFor(() => expect(vi.mocked(callMcpTool).mock.calls.length).toBeGreaterThan(1));
    } finally {
      vi.useRealTimers();
    }
  });
});
