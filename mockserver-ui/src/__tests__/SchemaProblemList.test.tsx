import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, waitFor, within } from '@testing-library/react';
import SchemaProblemList from '../components/SchemaProblemList';
import ExplainUnmatchedDialog from '../components/ExplainUnmatchedDialog';
import ExplainRequestDialog from '../components/ExplainRequestDialog';
import DebugMismatchDialog from '../components/DebugMismatchDialog';
import userEvent from '@testing-library/user-event';
import { useDashboardStore } from '../store';
import { explainUnmatched } from '../lib/explainUnmatched';
import { explainRequest } from '../lib/explainRequest';
import type { SchemaProblem } from '../lib/schemaProblems';

vi.mock('../lib/explainUnmatched', () => ({
  explainUnmatched: vi.fn(),
}));

vi.mock('../lib/explainRequest', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../lib/explainRequest')>()),
  explainRequest: vi.fn(),
}));

const connectionParams = { host: 'localhost', port: '1080', secure: false };

const typeProblem: SchemaProblem = {
  kind: 'TYPE',
  schemaType: 'JSON_SCHEMA',
  keyword: 'type',
  location: '$.id',
  pointer: '/id',
  expected: 'an integer',
  found: '"abc"',
  message: 'expected an integer, found "abc"',
};

const undecidedProblem: SchemaProblem = {
  kind: 'UNDECIDED',
  message: 'the schema cannot be checked, because its $ref "#/definitions/missing" does not resolve to anything in the schema',
  hint: 'correct the $ref or add what it refers to',
};

beforeEach(() => {
  vi.clearAllMocks();
});

describe('SchemaProblemList', () => {
  it('lists each problem with its keyword, location, message, alternative and hint', () => {
    render(
      <SchemaProblemList
        field="body"
        problems={[typeProblem, { ...undecidedProblem }, { kind: 'REQUIRED', keyword: 'required', location: '$.card', message: 'required field is missing', branch: 'alternative 1 of 2' }]}
      />,
    );
    const list = screen.getByRole('list', { name: 'body schema problems' });
    const items = within(list).getAllByRole('listitem');
    expect(items).toHaveLength(3);
    expect(items[0]).toHaveTextContent('type$.idexpected an integer, found "abc"');
    expect(items[1]).toHaveTextContent('undecided');
    expect(within(items[1]!).getByText('correct the $ref or add what it refers to').tagName).toBe('EM');
    expect(items[2]).toHaveTextContent('required field is missing (alternative 1 of 2)');
  });

  it('renders nothing when the field has no schema problems', () => {
    const { container } = render(<SchemaProblemList field="path" problems={undefined} />);
    expect(container).toBeEmptyDOMElement();
  });
});

describe('the explain dialogs render the server\'s schemaProblems', () => {
  it('ExplainUnmatchedDialog shows the body field\'s problems under its difference', async () => {
    vi.mocked(explainUnmatched).mockResolvedValue({
      correlationId: 'c',
      timestamp: 't',
      unmatchedRequestCount: 1,
      truncated: false,
      unmatchedRequests: [{
        method: 'POST',
        path: '/orders',
        totalExpectationsEvaluated: 1,
        closestExpectations: [{
          expectationId: 'exp-1',
          expectationMethod: 'POST',
          expectationPath: '/orders',
          matches: false,
          matchedFieldCount: 18,
          totalFieldCount: 19,
          differingFieldCount: 1,
          differences: { body: ['json schema match failed because:\n\n  1 error:\n   - $.id: expected an integer, found "abc"'] },
          remediation: { body: 'request body does not match the expected JSON schema' },
          schemaProblems: { body: [typeProblem] },
        }],
      }],
    });

    render(<ExplainUnmatchedDialog open onClose={() => {}} connectionParams={connectionParams} />);

    const list = await screen.findByRole('list', { name: 'body schema problems' });
    expect(within(list).getByText('$.id')).toBeInTheDocument();
    expect(within(list).getByText('expected an integer, found "abc"')).toBeInTheDocument();
  });

  it('ExplainRequestDialog shows a skipped expectation\'s problems under its difference', async () => {
    vi.mocked(explainRequest).mockResolvedValue({
      correlationId: 'abc',
      request: { method: 'POST', path: '/orders' },
      atArrival: { outcome: 'NO_MATCH' },
      expectationsChangedSince: false,
      skippedExpectations: [{
        expectationId: 'exp-1',
        expectationMethod: 'POST',
        expectationPath: '/orders',
        reason: 'FIELDS_DIFFER',
        explanation: 'the request differs on: headers',
        differences: { headers: ['schema match failed because:\n\n  1 error:\n   - X-Count: expected an integer, found "zero"'] },
        schemaProblems: { headers: [{ kind: 'TYPE', keyword: 'type', location: 'X-Count', message: 'expected an integer, found "zero"' }] },
      }],
      shadowedExpectations: [],
      totalExpectations: 1,
      evaluatedExpectations: 1,
      truncated: false,
    });

    render(<ExplainRequestDialog open onClose={() => {}} connectionParams={connectionParams} correlationId="abc" />);

    await waitFor(() => expect(screen.getByRole('list', { name: 'headers schema problems' })).toBeInTheDocument());
    expect(within(screen.getByRole('list', { name: 'headers schema problems' })).getByText('X-Count')).toBeInTheDocument();
  });

  it('DebugMismatchDialog shows a result\'s problems under its difference', async () => {
    useDashboardStore.setState({
      debugMismatchOpen: true,
      debugMismatchLoading: false,
      debugMismatchError: null,
      debugMismatchResult: {
        correlationId: 'c',
        timestamp: 't',
        totalExpectations: 1,
        evaluatedExpectations: 1,
        closestMatch: { expectationId: 'exp-1', matchedFields: 18, totalFields: 19 },
        results: [{
          expectationId: 'exp-1',
          expectationMethod: 'POST',
          expectationPath: '/orders',
          matches: false,
          matchedFieldCount: 18,
          totalFieldCount: 19,
          differences: { body: ['json schema match failed because:\n\n  1 error:\n   - $.id: expected an integer, found "abc"'] },
          schemaProblems: { body: [typeProblem] },
        }],
      },
    });
    render(<DebugMismatchDialog connectionParams={connectionParams} />);

    await userEvent.setup().click(screen.getByText('POST /orders'));

    const list = screen.getByRole('list', { name: 'body schema problems' });
    expect(within(list).getByText('$.id')).toBeInTheDocument();
  });
});
