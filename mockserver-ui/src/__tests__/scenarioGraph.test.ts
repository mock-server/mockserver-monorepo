import { describe, it, expect } from 'vitest';
import {
  buildScenarioGraphModel,
  toScenarioMermaid,
  buildStateIdMap,
} from '../lib/scenarioGraph';

describe('scenarioGraph — model building', () => {
  it('folds the current state, observed states and transition endpoints into the state set', () => {
    const model = buildScenarioGraphModel(
      ['started'],
      [{ from: 'started', to: 'paid' }],
      'paid',
    );
    // current state first, then observed, then transition endpoints — de-duplicated.
    expect(model.states).toEqual(['paid', 'started']);
    expect(model.transitions).toEqual([{ from: 'started', to: 'paid' }]);
    expect(model.currentState).toBe('paid');
  });

  it('de-duplicates repeated transitions and ignores self / empty transitions', () => {
    const model = buildScenarioGraphModel(
      [],
      [
        { from: 'a', to: 'b' },
        { from: 'a', to: 'b' },
        { from: 'x', to: 'x' },
        { from: '', to: 'b' },
        { from: 'b', to: '  ' },
      ],
      null,
    );
    expect(model.transitions).toEqual([{ from: 'a', to: 'b' }]);
  });

  it('trims whitespace and skips blank states', () => {
    const model = buildScenarioGraphModel(['  ', ' open '], [], ' open ');
    expect(model.states).toEqual(['open']);
  });
});

describe('scenarioGraph — id mapping', () => {
  it('gives each distinct state an opaque id in first-seen order', () => {
    const ids = buildStateIdMap(['order placed', 'order-placed', 'note', '', 'order placed']);
    expect([...ids.entries()]).toEqual([
      ['order placed', 's0'],
      ['order-placed', 's1'],
      ['note', 's2'],
      ['', 's3'],
    ]);
  });
});

describe('scenarioGraph — Mermaid rendering', () => {
  it('returns an empty string when there are no states', () => {
    expect(toScenarioMermaid(buildScenarioGraphModel([], [], null))).toBe('');
  });

  it('builds a stateDiagram-v2 with states, transitions and a highlighted current state', () => {
    const model = buildScenarioGraphModel(
      ['started'],
      [{ from: 'started', to: 'paid' }],
      'paid',
    );
    expect(toScenarioMermaid(model).split('\n')).toEqual([
      'stateDiagram-v2',
      '  s0 : paid',
      '  s1 : started',
      '  [*] --> s0',
      '  s1 --> s0',
      '  classDef current fill:#1976d2,color:#fff,stroke:#0d47a1,stroke-width:2px',
      '  class s0 current',
    ]);
  });

  it('keeps state names out of ids and encodes them in the description', () => {
    const model = buildScenarioGraphModel(
      ['order placed'],
      [{ from: 'order placed', to: "%%{init:{'theme':'forest'}}%% [x](https://e.co) <b>" }],
      'order placed',
    );
    const src = toScenarioMermaid(model);
    expect(src).toContain('s0 : order placed');
    expect(src).toContain(
      's1 : #37;#37;#123;init#58;#123;#39;theme#39;#58;#39;forest#39;#125;#125;#37;#37; #91;x#93;#40;https#58;#47;#47;e#46;co#41; #60;b#62;',
    );
    expect(src).toContain('s0 --> s1');
    // Outside the fixed syntax, only letters, digits, spaces and entity codes appear.
    const descriptions = src.split('\n').filter((line) => / : /.test(line)).map((line) => line.split(' : ')[1]);
    for (const text of descriptions) expect(text).toMatch(/^([A-Za-z0-9 ]|#[0-9]+;)*$/);
  });
});
