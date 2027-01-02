import { describe, it, expect } from 'vitest';
import { render, screen, waitForElementToBeRemoved, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ThemeProvider } from '@mui/material/styles';
import { buildTheme } from '../theme';
import ErrorAlert from '../components/ErrorAlert';
import { parseServerError } from '../lib/serverError';

type Fixture = { response: { status: number; text: string; json: Record<string, unknown> } };
const fixtureModules = import.meta.glob('../../../test-fixtures/errors/*.json', { eager: true, import: 'default' }) as Record<string, Fixture>;
function fixture(name: string): Fixture['response'] {
  const found = fixtureModules[`../../../test-fixtures/errors/${name}`];
  if (!found) throw new Error(`no error fixture ${name}`);
  return found.response;
}

function renderAlert(ui: React.ReactElement, mode: 'light' | 'dark' = 'light') {
  return render(<ThemeProvider theme={buildTheme(mode)}>{ui}</ThemeProvider>);
}

describe('ErrorAlert', () => {
  it('shows the server message word for word, its hint, kind and status, and is announced', () => {
    const { status, json } = fixture('expectation-unknown-field.json');
    renderAlert(<ErrorAlert error={parseServerError(status, JSON.stringify(json))} title="Could Not Save" />);
    const alert = screen.getByRole('alert');
    expect(within(alert).getByText('Could Not Save')).toBeInTheDocument();
    expect(within(alert).getByTestId('error-alert-message')).toHaveTextContent(json.message as string);
    expect(within(alert).getByText('Hint: did you mean "path"?')).toBeInTheDocument();
    expect(within(alert).getByText('HTTP 400 · INVALID_EXPECTATION')).toBeInTheDocument();
    expect(within(alert).getByRole('link', { name: 'About This Error' })).toHaveAttribute('href', json.docs as string);
    expect(document.activeElement).toBe(document.body);
  });

  it('lists each problem and the fix from the text form', () => {
    const { status, text } = fixture('expectation-two-entries-invalid.json');
    renderAlert(<ErrorAlert error={parseServerError(status, text)} />);
    const list = screen.getByRole('list', { name: 'Problems' });
    expect(within(list).getAllByRole('listitem').map((li) => li.textContent)).toEqual([
      '$[0].httpResponse.statusCode: expected an integer, found "abc"',
      '$[1].httpRequest.path: expected a string, found 123',
    ]);
    expect(screen.getByText('Fix: correct each problem listed and send the expectation again')).toBeInTheDocument();
  });

  it('shows the quoted line of a document it could not parse, in both forms, with the caret kept under its position', () => {
    const { status, text, json } = fixture('asyncapi-load-not-yaml.json');
    for (const body of [JSON.stringify(json), text]) {
      const { unmount } = renderAlert(<ErrorAlert error={parseServerError(status, body)} />);
      const excerpt = screen.getByLabelText('Excerpt');
      expect(excerpt.tagName).toBe('PRE');
      expect(excerpt.textContent).toBe(json.excerpt);
      expect(excerpt.textContent).toBe('info: {title: orders [\n' + ' '.repeat(21) + '^');
      unmount();
    }
  });

  it('shows no excerpt, and the hint saying why, when the server left out a line that may hold a credential', () => {
    const { status, text, json } = fixture('asyncapi-load-not-yaml-credential.json');
    for (const body of [JSON.stringify(json), text]) {
      const { unmount } = renderAlert(<ErrorAlert error={parseServerError(status, body)} />);
      expect(screen.queryByLabelText('Excerpt')).toBeNull();
      expect(screen.getByText(/the line is not shown because it may hold a credential$/)).toBeInTheDocument();
      expect(document.body.textContent).not.toContain('key-0123456789');
      unmount();
    }
  });

  it('keeps the whole text under Details, closed until asked, with its state announced', async () => {
    const user = userEvent.setup();
    const { status, text } = fixture('verify-not-received.json');
    renderAlert(<ErrorAlert error={parseServerError(status, text)} />);
    const toggle = screen.getByRole('button', { name: 'Details' });
    expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(screen.queryByLabelText('Error details')).not.toBeInTheDocument();
    await user.click(toggle);
    expect(screen.getByRole('button', { name: 'Hide Details' })).toHaveAttribute('aria-expanded', 'true');
    expect(screen.getByLabelText('Error details').textContent).toBe(text);
    await user.click(screen.getByRole('button', { name: 'Hide Details' }));
    await waitForElementToBeRemoved(() => screen.queryByLabelText('Error details'));
  });

  it('reads a 9.4.1 plain-text error: its first line, its problem, and the rest under Details', () => {
    const body =
      'incorrect expectation json format for:\n\n  {"httpRequest":{"paths":"/x"}}\n\n schema validation errors:\n\n  1 error:\n   - $.httpRequest.paths: is not defined in the schema\n';
    renderAlert(<ErrorAlert error={parseServerError(400, body)} />);
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('incorrect expectation json format for:');
    expect(screen.getByRole('listitem')).toHaveTextContent('$.httpRequest.paths: is not defined in the schema');
    expect(screen.getByText('HTTP 400')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Details' })).toBeInTheDocument();
  });

  it('shows control and bidirectional characters as escapes', () => {
    renderAlert(<ErrorAlert error={parseServerError(400, 'bad \u202evalue\u001b[0m')} />);
    expect(screen.getByTestId('error-alert-message').textContent).toBe('bad \\u202evalue\\u001b[0m');
  });

  it('cuts a very long message and keeps it all under Details', async () => {
    const user = userEvent.setup();
    const long = 'x'.repeat(2000);
    renderAlert(<ErrorAlert error={parseServerError(500, long)} />);
    expect(screen.getByTestId('error-alert-message').textContent).toBe(`${'x'.repeat(500)}… (1500 more characters not shown)`);
    await user.click(screen.getByRole('button', { name: 'Details' }));
    expect(screen.getByLabelText('Error details').textContent).toBe(long);
  });

  it('shows an unavailable feature as information, in the server words when it gave a kind', () => {
    const disabled = parseServerError(
      403,
      JSON.stringify({ message: 'WASM rules are turned off', kind: 'FEATURE_DISABLED', docs: 'https://x', text: 'WASM rules are turned off' }),
    );
    const unavailable = { title: 'WASM Not Available', message: 'This server does not offer WASM rules.' };
    const { unmount } = renderAlert(<ErrorAlert error={disabled} title="Could Not Load" unavailable={unavailable} />);
    expect(screen.getByText('WASM Not Available')).toBeInTheDocument();
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('WASM rules are turned off');
    expect(screen.getByRole('alert')).toHaveClass('MuiAlert-colorInfo');
    unmount();

    renderAlert(<ErrorAlert error={parseServerError(404, '', 'Not Found')} title="Could Not Load" unavailable={unavailable} />);
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('This server does not offer WASM rules.');
    expect(screen.getByText('HTTP 404')).toBeInTheDocument();
  });

  it('shows a real error with the same props as an error', () => {
    const unavailable = { title: 'Not Available', message: 'nope' };
    renderAlert(<ErrorAlert error={parseServerError(500, 'boom')} title="Could Not Load" unavailable={unavailable} />, 'dark');
    expect(screen.getByText('Could Not Load')).toBeInTheDocument();
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('boom');
    expect(screen.getByRole('alert')).toHaveClass('MuiAlert-colorError');
  });

  it('accepts a message of its own and any thrown value', () => {
    const { unmount } = renderAlert(<ErrorAlert message="Pick a file first" details="more" />);
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('Pick a file first');
    unmount();
    renderAlert(<ErrorAlert error={new TypeError('Failed to fetch')} />);
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('Couldn’t reach the MockServer — is it still running?');
  });

  it("links only to the project's own errors page", () => {
    const withDocs = (docs: string) => parseServerError(400, JSON.stringify({ message: 'm', kind: 'X', docs, text: 'm' }));
    for (const docs of ['javascript:alert(1)', 'https://evil.example/errors.html', 'http://www.mock-server.com/x', 'https://www.mock-server.com.evil.example/']) {
      const { unmount } = renderAlert(<ErrorAlert error={withDocs(docs)} />);
      expect(screen.queryByRole('link'), docs).not.toBeInTheDocument();
      unmount();
    }
    renderAlert(<ErrorAlert error={withDocs('https://www.mock-server.com/mock_server/errors.html#X')} />);
    expect(screen.getByRole('link', { name: 'About This Error' })).toHaveAttribute('href', 'https://www.mock-server.com/mock_server/errors.html#X');
  });

  it('renders a Close button when it can be closed, and forwards its test id', async () => {
    const user = userEvent.setup();
    let closed = 0;
    renderAlert(<ErrorAlert error={parseServerError(500, 'boom')} onClose={() => (closed += 1)} data-testid="my-error" />);
    expect(screen.getByRole('alert')).toBe(screen.getByTestId('my-error'));
    await user.click(screen.getByRole('button', { name: 'Close' }));
    expect(closed).toBe(1);
  });

  it('offers no Details for a one-line error, and no Close button unless asked', () => {
    renderAlert(<ErrorAlert error={parseServerError(400, 'incorrect verification json format')} />);
    expect(screen.getByTestId('error-alert-message')).toHaveTextContent('incorrect verification json format');
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
  });

  it('lets the keyboard reach the message and the problem list, which can scroll', async () => {
    const user = userEvent.setup();
    const { status, text } = fixture('expectation-two-entries-invalid.json');
    renderAlert(<ErrorAlert error={parseServerError(status, text)} />);
    await user.tab();
    expect(document.activeElement).toBe(screen.getByRole('region', { name: 'Error message' }));
    await user.tab();
    expect(document.activeElement).toBe(screen.getByRole('list', { name: 'Problems' }));
  });

  it('cuts before it escapes, and bounds the hint and the fix', () => {
    const message = `${'x'.repeat(499)}\u202e${'y'.repeat(10)}`;
    const hint = `h${'i'.repeat(1000)}`;
    const fix = `f${'x'.repeat(1000)}`;
    renderAlert(<ErrorAlert error={{ message, hint, fix }} />);
    expect(screen.getByTestId('error-alert-message').textContent).toBe(`${'x'.repeat(499)}\\u202e… (10 more characters not shown)`);
    expect(screen.getByText(/^Hint: h/).textContent).toBe(`Hint: h${'i'.repeat(499)}… (501 more characters not shown)`);
    expect(screen.getByText(/^Fix: f/).textContent).toBe(`Fix: f${'x'.repeat(499)}… (501 more characters not shown)`);
  });
});
