/**
 * A rejected Expectation JSON import lists where the server placed each problem in the pasted text, in the server's
 * words; each location selects its range, and the next edit clears them.
 */
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, within, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { ThemeProvider } from '@mui/material/styles';
import { buildTheme } from '../theme';
import ImportForm from '../components/ImportForm';

vi.mock('../lib/mcpClient', () => ({
  buildBaseUrl: () => 'http://127.0.0.1:1080',
}));

interface Fixture {
  response: { json: Record<string, unknown> & { problems: Record<string, unknown>[] } };
}
const fixtures = import.meta.glob('../../../test-fixtures/errors/expectation-*.json', { eager: true, import: 'default' }) as Record<string, Fixture>;
function fixtureJson(name: string): Fixture['response']['json'] {
  const found = Object.entries(fixtures).find(([path]) => path.endsWith(`/${name}.json`));
  if (!found) throw new Error(`no fixture ${name}`);
  return structuredClone(found[1].response.json);
}

const params = { host: '127.0.0.1', port: '1080', secure: false };
let requests: { url: string; init?: RequestInit }[] = [];

function respond(status: number, body: unknown) {
  requests = [];
  vi.stubGlobal(
    'fetch',
    vi.fn(async (url: string, init?: RequestInit) => {
      requests.push({ url, init });
      const text = typeof body === 'string' ? body : JSON.stringify(body);
      return new Response(text, { status });
    }),
  );
}

function renderForm() {
  return render(
    <ThemeProvider theme={buildTheme('light')}>
      <ImportForm connectionParams={params} />
    </ThemeProvider>,
  );
}

async function importText(user: ReturnType<typeof userEvent.setup>, text: string) {
  await user.click(screen.getByLabelText('Expectation JSON content'));
  await user.paste(text);
  await user.click(screen.getByRole('button', { name: 'Import' }));
}

/** 1-based line and column of `needle` in `text`. */
function lineAndColumn(text: string, needle: string): string {
  const before = text.substring(0, text.indexOf(needle)).split('\n');
  return `Line ${before.length}, Column ${(before[before.length - 1] ?? '').length + 1}`;
}

describe('ImportForm server problem markers', () => {
  beforeEach(() => {
    requests = [];
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('places each problem of an array, selects it, and clears on the next edit', async () => {
    const user = userEvent.setup();
    respond(400, fixtureJson('expectation-two-entries-invalid'));
    const text = '[\n  {"httpRequest": {"path": "/a"}, "httpResponse": {"statusCode": "abc"}},\n  {"httpRequest": {"path": 123}, "httpResponse": {}}\n]';
    renderForm();
    await importText(user, text);

    const list = await screen.findByTestId('import-problem-markers');
    const items = within(list).getAllByRole('listitem');
    expect(items.map((item) => item.textContent)).toEqual([
      `${lineAndColumn(text, '"abc"')}: expected an integer, found "abc"`,
      `${lineAndColumn(text, '123')}: expected a string, found 123`,
    ]);
    expect(requests[0]?.init?.headers).toMatchObject({ Accept: 'application/json' });
    // the server's error is still shown as before
    expect(screen.getByText('incorrect expectation json format: 2 errors')).toBeInTheDocument();

    const textarea = screen.getByLabelText('Expectation JSON content') as HTMLTextAreaElement;
    expect(textarea).toHaveAttribute('aria-invalid', 'true');
    expect(textarea).toHaveAttribute('aria-describedby', list.id);
    await user.click(within(list).getByRole('button', { name: lineAndColumn(text, '123') }));
    expect(textarea.value.substring(textarea.selectionStart, textarea.selectionEnd)).toBe('123');

    await user.type(textarea, ' ');
    expect(screen.queryByTestId('import-problem-markers')).not.toBeInTheDocument();
    expect(textarea).toHaveAttribute('aria-invalid', 'false');
  });

  it('places the problem of a single expectation, which the dashboard sent as a one-entry array', async () => {
    const user = userEvent.setup();
    const json = fixtureJson('expectation-unknown-field');
    // a single object is sent as [object], so the server locates its problem in entry 0
    json.problems = json.problems.map((p) => ({ ...p, location: '$[0].httpRequest.paht', pointer: '/0/httpRequest/paht' }));
    respond(400, json);
    const text = '{\n  "httpRequest": {"paht": "/orders"},\n  "httpResponse": {"statusCode": 200}\n}';
    renderForm();
    await importText(user, text);

    const list = await screen.findByTestId('import-problem-markers');
    expect(within(list).getByRole('listitem').textContent).toBe(
      `${lineAndColumn(text, '"paht"')}: field is not allowed, the schema does not allow additional properties\nHint: did you mean "path"?`,
    );
  });

  it('places nothing when the server answers in text, and a later success clears it all', async () => {
    const user = userEvent.setup();
    respond(400, 'incorrect expectation json format: $.httpRequest.paht: field is not allowed\nkind: INVALID_EXPECTATION\ndocs: https://www.mock-server.com/mock_server/errors.html#INVALID_EXPECTATION');
    renderForm();
    await importText(user, '[{"httpRequest": {"paht": "/x"}}]');
    expect(await screen.findByText(/field is not allowed/)).toBeInTheDocument();
    expect(screen.queryByTestId('import-problem-markers')).not.toBeInTheDocument();

    respond(201, [{ id: 'a' }]);
    await user.click(screen.getByRole('button', { name: 'Import' }));
    await waitFor(() => expect(screen.queryByText(/field is not allowed/)).not.toBeInTheDocument());
  });
});
