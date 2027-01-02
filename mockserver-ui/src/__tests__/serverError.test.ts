import { describe, it, expect } from 'vitest';
import {
  describeError,
  ensureOk,
  isFeatureUnavailable,
  NETWORK_ERROR_MESSAGE,
  parseServerError,
  ServerError,
  shorten,
  visibleText,
} from '../lib/serverError';

interface Fixture {
  description: string;
  response: {
    status: number;
    text: string;
    json: {
      message: string;
      kind: string;
      fix?: string;
      excerpt?: string;
      docs: string;
      problems?: { location?: string; message: string; hint?: string; branch?: string }[];
      problemsNotShown?: number;
    };
  };
}

// the error fixtures every client and UI reads (test-fixtures/errors/README.md)
const fixtureModules = import.meta.glob('../../../test-fixtures/errors/*.json', { eager: true, import: 'default' }) as Record<string, Fixture>;
const fixtures: [string, Fixture][] = Object.entries(fixtureModules).map(([path, fixture]) => [path.split('/').pop() ?? path, fixture]);

function headline(p: { location?: string; message: string; branch?: string }): string {
  return `${p.location ? `${p.location}: ` : ''}${p.message}${p.branch ? ` (${p.branch})` : ''}`;
}

describe('serverError: the shared error fixtures', () => {
  it('finds every fixture', () => {
    expect(fixtures.length).toBeGreaterThanOrEqual(12);
    expect(fixtures.some(([, fixture]) => fixture.response.json.excerpt !== undefined)).toBe(true);
  });

  describe.each(fixtures)('%s', (_name, fixture) => {
    const { status, text, json } = fixture.response;
    const fromJson = parseServerError(status, JSON.stringify(json));
    const fromText = parseServerError(status, text);

    it('reads the JSON form as the server wrote it', () => {
      expect(fromJson.status).toBe(status);
      expect(fromJson.message).toBe(json.message);
      expect(fromJson.kind).toBe(json.kind);
      expect(fromJson.fix).toBe(json.fix);
      expect(fromJson.excerpt).toBe(json.excerpt);
      expect(fromJson.docs).toBe(json.docs);
      expect(fromJson.problemsNotShown).toBe(json.problemsNotShown);
      // a single problem the message already names is not listed again; only its hint is kept
      for (const problem of json.problems ?? []) {
        if (fromJson.problems.length > 0) expect(fromJson.problems.map((p) => p.headline)).toContain(headline(problem));
        else expect(json.message.endsWith(headline(problem))).toBe(true);
      }
      expect(fromJson.details).toBe(json.message === text ? undefined : text);
    });

    it('reads the text form to the same message, kind, fix and problems', () => {
      expect(fromText.status).toBe(status);
      expect(fromText.details ?? fromText.message).toBe(text.trim() === fromText.message ? fromText.message : text);
      if (status === 406) {
        // a verification's text is its report, whose first line begins with the message and carries no kind
        expect(fromText.kind).toBeUndefined();
        expect(fromText.message.startsWith(json.message)).toBe(true);
        return;
      }
      expect(fromText.message).toBe(json.message);
      expect(fromText.kind).toBe(json.kind);
      expect(fromText.fix).toBe(json.fix);
      expect(fromText.excerpt).toBe(json.excerpt);
      expect(fromText.docs).toBe(json.docs);
      expect(fromText.hint).toBe(fromJson.hint);
      expect(fromText.problems.map((p) => p.headline)).toEqual(fromJson.problems.map((p) => p.headline));
      expect(fromText.problems.map((p) => p.hint)).toEqual(fromJson.problems.map((p) => p.hint));
    });
  });
});

describe('serverError: older servers and other bodies', () => {
  it('reads a 9.4.1 schema error: the first line, and each $.path problem', () => {
    const body =
      'incorrect expectation json format for:\n\n  {\n    "httpRequest" : { "paths" : "/somePath" }\n  }\n\n schema validation errors:\n\n  1 error:\n   - $.httpRequest.paths: is not defined in the schema and the schema does not allow additional properties\n';
    const error = parseServerError(400, body);
    expect(error.message).toBe('incorrect expectation json format for:');
    expect(error.kind).toBeUndefined();
    expect(error.problems.map((p) => p.headline)).toEqual([
      '$.httpRequest.paths: is not defined in the schema and the schema does not allow additional properties',
    ]);
    expect(error.details).toBe(body);
  });

  it('reads an older { "error": ... } envelope without rewording it', () => {
    const error = parseServerError(400, JSON.stringify({ error: 'path must start with /' }));
    expect(error.message).toBe('path must start with /');
    expect(error.details).toBeUndefined();
    expect(error.kind).toBeUndefined();
  });

  it('keeps a multi-line envelope whole under details', () => {
    const error = parseServerError(409, JSON.stringify({ error: 'already exists\nid: abc' }));
    expect(error.message).toBe('already exists');
    expect(error.details).toBe('already exists\nid: abc');
  });

  it('reads { "error": { "message": ... } } and { "message": ... }', () => {
    expect(parseServerError(500, JSON.stringify({ error: { message: 'boom' } })).message).toBe('boom');
    expect(parseServerError(500, JSON.stringify({ message: 'bang' })).message).toBe('bang');
  });

  it('names only the status for an empty body', () => {
    expect(parseServerError(404, '', 'Not Found').message).toBe('HTTP 404 Not Found');
    expect(parseServerError(503, '   ').message).toBe('HTTP 503');
  });

  it('keeps JSON with no error field as details', () => {
    const error = parseServerError(500, '{"unexpected":true}', 'Internal Server Error');
    expect(error.message).toBe('HTTP 500 Internal Server Error');
    expect(error.details).toBe('{"unexpected":true}');
  });

  it('reads the optional parts of the text form', () => {
    const body = [
      'invalid load scenario: 2 errors',
      ' - $.stages[0].vus: must be at least 1',
      '   hint: use 1 or more',
      ' - $.stages[1].vus: must be at least 1',
      ' - and 3 more not shown',
      'fix: correct each problem listed',
      'example:',
      '  {"vus": 1}',
      '  {"vus": 2}',
      'excerpt:',
      '    stages: [{vus: 0 [',
      '                     ^',
      'setting: maxLoadScenarioVus=100',
      'correlation id: abc-123',
      'kind: INVALID_REQUEST',
      'docs: https://www.mock-server.com/mock_server/errors.html#INVALID_REQUEST',
    ].join('\r\n');
    const error = parseServerError(400, body);
    expect(error.message).toBe('invalid load scenario: 2 errors');
    expect(error.problems).toHaveLength(2);
    expect(error.problems[0]?.hint).toBe('use 1 or more');
    expect(error.problemsNotShown).toBe(3);
    expect(error.fix).toBe('correct each problem listed');
    expect(error.example).toBe('{"vus": 1}\n{"vus": 2}');
    expect(error.excerpt).toBe('stages: [{vus: 0 [\n                 ^');
    expect(error.setting).toEqual({ name: 'maxLoadScenarioVus', value: '100' });
    expect(error.correlationId).toBe('abc-123');
    expect(error.kind).toBe('INVALID_REQUEST');
  });

  it('is not fooled by text that only mentions a kind', () => {
    const error = parseServerError(400, 'kind: of broken\nsomething else');
    expect(error.kind).toBeUndefined();
    expect(error.message).toBe('kind: of broken');
  });
});

describe('ensureOk and serverError(res)', () => {
  it('throws the server error for a failed response and nothing for a good one', async () => {
    await expect(ensureOk(new Response('{}', { status: 200 }))).resolves.toBeUndefined();
    const failure = ensureOk(new Response('not valid JSON at line 1, column 2: it ends\nkind: MALFORMED_JSON\ndocs: https://x/#M', { status: 400 }));
    await expect(failure).rejects.toBeInstanceOf(ServerError);
    await expect(failure).rejects.toMatchObject({ status: 400, kind: 'MALFORMED_JSON', message: 'not valid JSON at line 1, column 2: it ends' });
  });

  it('reads a test double that only offers json()', async () => {
    const res = { ok: false, status: 409, statusText: 'Conflict', json: async () => ({ error: 'taken' }) } as unknown as Response;
    await expect(ensureOk(res)).rejects.toMatchObject({ status: 409, message: 'taken' });
  });
});

describe('describeError', () => {
  it('reports a fetch that never reached MockServer', () => {
    for (const message of ['Failed to fetch', 'Load failed', 'NetworkError when attempting to fetch resource', 'connect ECONNREFUSED 127.0.0.1:1080']) {
      const error = describeError(new TypeError(message));
      expect(error.message).toBe(NETWORK_ERROR_MESSAGE);
      expect(error.network).toBe(true);
      expect(error.details).toBe(message);
    }
  });

  it('keeps any other error by its own message, and a programming TypeError is not a network error', () => {
    expect(describeError(new Error('something specific broke')).message).toBe('something specific broke');
    expect(describeError(new TypeError("Cannot read properties of undefined (reading 'x')")).network).toBeUndefined();
    expect(describeError('plain string failure').message).toBe('plain string failure');
    expect(describeError(undefined).message).toBe('An unexpected error occurred.');
  });

  it('passes a server error and a display error through', () => {
    const server = parseServerError(400, 'bad');
    expect(describeError(server)).toBe(server);
    const shown = { message: 'mine', details: 'more' };
    expect(describeError(shown)).toBe(shown);
  });
});

describe('isFeatureUnavailable', () => {
  const kinded = (status: number, kind: string) =>
    parseServerError(status, JSON.stringify({ message: 'm', kind, docs: 'https://x', text: 'm' }));

  it('reads the kind when the server sends one', () => {
    expect(isFeatureUnavailable(kinded(404, 'UNKNOWN_ENDPOINT'))).toBe(true);
    expect(isFeatureUnavailable(kinded(403, 'FEATURE_DISABLED'))).toBe(true);
    expect(isFeatureUnavailable(kinded(501, 'NOT_SUPPORTED'))).toBe(true);
    expect(isFeatureUnavailable(kinded(404, 'NOT_FOUND'))).toBe(false);
    expect(isFeatureUnavailable(kinded(403, 'FORBIDDEN'))).toBe(false);
  });

  it('reads the status from a server without kinds, whatever the text says', () => {
    expect(isFeatureUnavailable(parseServerError(404, ''))).toBe(true);
    expect(isFeatureUnavailable(parseServerError(501, 'not here'))).toBe(true);
    expect(isFeatureUnavailable(parseServerError(500, 'HTTP 404 Not Found'))).toBe(false);
    expect(isFeatureUnavailable(new Error('MockServer returned 404: Not Found'))).toBe(false);
  });
});

describe('visibleText and shorten', () => {
  it('shows control and bidirectional characters as escapes, keeping tabs and newlines', () => {
    expect(visibleText('a\u001b[31mb\u202ec\u2066d\u0085e\tf\ng')).toBe('a\\u001b[31mb\\u202ec\\u2066d\\u0085e\tf\ng');
  });

  it('cuts without splitting a surrogate pair and says how much is left', () => {
    expect(shorten('abcdef', 10)).toBe('abcdef');
    expect(shorten('abcdef', 3)).toBe('abc… (3 more characters not shown)');
    expect(shorten('ab😀cd', 3)).toBe('ab… (4 more characters not shown)');
  });
});
