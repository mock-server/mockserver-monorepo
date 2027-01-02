import { describe, it, expect } from 'vitest';
import {
  MAX_PLACED_PROBLEMS,
  markerMessage,
  pointerProblems,
  pointerTokens,
  problemMarkers,
  problemsUnder,
  resolvePointers,
  unwrapSingleEntry,
} from '../lib/jsonPointerRange';
import { parseServerError } from '../lib/serverError';

interface Fixture {
  request: { body: string };
  response: { text: string; json: unknown };
}
// the error fixtures every client and UI reads (test-fixtures/errors/README.md)
const fixtures = import.meta.glob('../../../test-fixtures/errors/expectation-*.json', { eager: true, import: 'default' }) as Record<string, Fixture>;
function fixture(name: string): Fixture {
  const found = Object.entries(fixtures).find(([path]) => path.endsWith(`/${name}.json`));
  if (!found) throw new Error(`no fixture ${name}`);
  return found[1];
}
const unknownField = fixture('expectation-unknown-field');
const twoEntries = fixture('expectation-two-entries-invalid');

/** The text `range` covers in `text`. */
function at(text: string, pointer: string, markKey = false): string {
  const range = resolvePointers(text, [pointer], [markKey])[0];
  if (!range) throw new Error('no range');
  return text.substring(range.start, range.end);
}

describe('resolvePointers', () => {
  const text = '{\n  "httpRequest": {\n    "paht": "/orders",\n    "headers": {"a": ["x", "y"]}\n  },\n  "times": 2\n}';

  it('marks a member at its key, a container member too', () => {
    expect(at(text, '/httpRequest/paht', true)).toBe('"paht"');
    expect(at(text, '/httpRequest')).toBe('"httpRequest"');
  });

  it('marks a scalar member at its value unless asked to mark the key', () => {
    expect(at(text, '/times')).toBe('2');
    expect(at(text, '/times', true)).toBe('"times"');
    expect(at(text, '/httpRequest/paht')).toBe('"/orders"');
  });

  it('marks an array entry at its value', () => {
    expect(at(text, '/httpRequest/headers/a/1')).toBe('"y"');
    expect(at('[{"a":1},{"b":2}]', '/1')).toBe('{');
  });

  it('marks the start of the document for the root pointer', () => {
    expect(resolvePointers('  \n {"a":1}', [''])[0]).toEqual({ start: 4, end: 5 });
    expect(resolvePointers('', [''])[0]).toEqual({ start: 0, end: 0 });
  });

  it('marks the nearest existing ancestor of a pointer that does not resolve', () => {
    expect(at(text, '/httpRequest/path')).toBe('"httpRequest"');
    expect(at(text, '/httpRequest/headers/a/7')).toBe('"a"');
    expect(at(text, '/missing/deeper')).toBe('{');
    // an array index is a plain decimal number
    expect(at('[1,2]', '/01')).toBe('[');
    expect(at('[1,2]', '/-')).toBe('[');
    // not a pointer at all
    expect(at(text, 'httpRequest')).toBe('{');
  });

  it('unescapes ~1 and ~0 in pointer tokens', () => {
    expect(pointerTokens('/a~1b/c~0d/~01')).toEqual(['a/b', 'c~d', '~1']);
    const json = '{"a/b": {"c~d": 1, "~1": 2}}';
    expect(at(json, '/a~1b/c~0d', true)).toBe('"c~d"');
    expect(at(json, '/a~1b/~01', true)).toBe('"~1"');
  });

  it('matches keys written with escapes', () => {
    expect(at('{"p\\u0061th": 1}', '/path', true)).toBe('"p\\u0061th"');
  });

  it('resolves a duplicate key to the last one, as the server reads it', () => {
    const json = '{"a": {"b": 1}, "a": {"c": 2}}';
    expect(resolvePointers(json, ['/a'])[0]?.start).toBe(json.lastIndexOf('"a"'));
    // b belongs to the first, hidden "a", so the pointer stops at the last "a"
    expect(at(json, '/a/b')).toBe('"a"');
    expect(resolvePointers(json, ['/a/b'])[0]?.start).toBe(json.lastIndexOf('"a"'));
    expect(at(json, '/a/c')).toBe('2');
  });

  it('skips whitespace, comments and trailing commas', () => {
    const json = '// expectations\n[\n  /* first */ {"httpRequest": {"paht": "/x",},},\n]';
    expect(at(json, '/0/httpRequest/paht', true)).toBe('"paht"');
  });

  it('keeps what it found when the text stops being JSON', () => {
    const json = '{"a": {"b": 1}, "c": ';
    expect(at(json, '/a/b')).toBe('1');
    expect(at(json, '/c')).toBe('"c"');
  });

  it('resolves many pointers in one pass, each in the same place as alone', () => {
    const pointers = ['/httpRequest/paht', '/times', '', '/httpRequest/headers/a/0'];
    const together = resolvePointers(text, pointers);
    pointers.forEach((pointer, i) => expect(together[i]).toEqual(resolvePointers(text, [pointer])[0]));
  });

  it('survives deep nesting without recursion', () => {
    const depth = 50_000;
    const json = '['.repeat(depth) + ']'.repeat(depth);
    expect(resolvePointers(json, ['/0/0/0'])[0]).toEqual({ start: 3, end: 4 });
  });
});

describe('problemMarkers', () => {
  it('gives 1-based lines and columns, in the server words with the hint', () => {
    const text = '{\n  "httpRequest": {\r\n    "paht": "/orders"\n  }\n}';
    const [marker] = problemMarkers(text, [
      { pointer: '/httpRequest/paht', kind: 'NOT_ALLOWED', message: 'field is not allowed', hint: 'did you mean "path"?' },
    ]);
    expect(marker).toMatchObject({ startLineNumber: 3, startColumn: 5, endLineNumber: 3, endColumn: 11 });
    expect(marker?.message).toBe('field is not allowed\nHint: did you mean "path"?');
    expect(text.substring(marker?.start ?? 0, marker?.end ?? 0)).toBe('"paht"');
  });

  it('shows control and bidirectional characters as escapes', () => {
    expect(markerMessage({ pointer: '', message: 'bad \u202e name\u0007', hint: 'use \u0000' })).toBe(
      'bad \\u202e name\\u0007\nHint: use \\u0000',
    );
  });

  it('gives an empty range one column', () => {
    const [marker] = problemMarkers('', [{ pointer: '', message: 'an expectation is required' }]);
    expect(marker).toMatchObject({ startLineNumber: 1, startColumn: 1, endLineNumber: 1, endColumn: 2 });
  });

  it('places at most 25 problems', () => {
    const problems = Array.from({ length: 40 }, (_, i) => ({ pointer: `/${i}`, message: `problem ${i}` }));
    expect(problemMarkers('[]', problems)).toHaveLength(MAX_PLACED_PROBLEMS);
  });
});

describe('pointerProblems', () => {
  it('reads every problem of the JSON error form, the pointer with it', () => {
    const error = parseServerError(400, JSON.stringify(unknownField.response.json));
    // the one problem is folded into the message for display, but still placed
    expect(error.problems).toHaveLength(0);
    expect(pointerProblems(error)).toEqual([
      {
        pointer: '/httpRequest/paht',
        kind: 'NOT_ALLOWED',
        message: 'field is not allowed, the schema does not allow additional properties',
        hint: 'did you mean "path"?',
      },
    ]);
  });

  it('places the problems of each entry of an array', () => {
    const error = parseServerError(400, JSON.stringify(twoEntries.response.json));
    const sent = twoEntries.request.body;
    const markers = problemMarkers(sent, pointerProblems(error));
    expect(markers.map((m) => sent.substring(m.start, m.end))).toEqual(['"abc"', '123']);
  });

  it('has none for the text form, an older server or any other error', () => {
    expect(pointerProblems(parseServerError(400, unknownField.response.text))).toEqual([]);
    expect(pointerProblems(parseServerError(400, '{"error":"bad"}'))).toEqual([]);
    expect(pointerProblems(new Error('Failed to fetch'))).toEqual([]);
  });

  it('keeps the root pointer and skips problems without one', () => {
    const body = JSON.stringify({
      message: 'm',
      kind: 'INVALID_EXPECTATION',
      problems: [{ pointer: '', message: 'empty' }, { location: '$.a', message: 'no pointer' }, { pointer: '/a', message: '' }],
    });
    expect(pointerProblems(parseServerError(400, body))).toEqual([{ pointer: '', message: 'empty' }]);
  });
});

describe('problemsUnder and unwrapSingleEntry', () => {
  const problems = [
    { pointer: '/httpRequest/body/json/a', message: 'inside' },
    { pointer: '/httpRequest/body', message: 'the body' },
    { pointer: '/httpRequest/bodyX', message: 'another field' },
    { pointer: '/httpRequest/path', message: 'elsewhere' },
  ];

  it('keeps the problems under a prefix, relative to it', () => {
    expect(problemsUnder(problems, '/httpRequest/body', '/json')?.map((p) => p.pointer)).toEqual(['/a', '']);
    expect(problemsUnder(problems, '/httpRequest/body')?.map((p) => p.pointer)).toEqual(['', '']);
    expect(problemsUnder(undefined, '/httpRequest/body')).toBeUndefined();
  });

  it('drops the array a single expectation was sent in', () => {
    expect(unwrapSingleEntry([{ pointer: '/0/httpRequest', message: 'x' }, { pointer: '/0', message: 'y' }, { pointer: '/01', message: 'z' }])
      .map((p) => p.pointer)).toEqual(['/httpRequest', '', '/01']);
  });
});
