import { describe, it, expect } from 'vitest';
import mermaidLib from 'mermaid';
import { parseCallGraph, buildRenderModel, toMermaid, type CallGraph } from '../lib/callGraph';

// graph shaped like explain_agent_run's callGraph for a tool-using turn
const RAW = {
  nodes: [
    { id: 'm0', kind: 'USER', label: 'weather in paris?' },
    { id: 'm1', kind: 'ASSISTANT', label: 'ASSISTANT' },
    { id: 'm1_tc0', kind: 'TOOL_CALL', label: 'get_weather' },
    { id: 'm2', kind: 'TOOL', label: 'TOOL' },
  ],
  edges: [
    { from: 'm0', to: 'm1', kind: 'NEXT' },
    { from: 'm1', to: 'm2', kind: 'NEXT' },
    { from: 'm1', to: 'm1_tc0', kind: 'INVOKES' },
    { from: 'm1_tc0', to: 'm2', kind: 'RESULT' },
  ],
};

describe('parseCallGraph', () => {
  it('parses a well-formed graph', () => {
    const g = parseCallGraph(RAW);
    expect(g).not.toBeNull();
    expect(g!.nodes.length).toBe(4);
    expect(g!.edges.length).toBe(4);
  });

  it('returns null for non-objects and tolerates missing arrays', () => {
    expect(parseCallGraph(null)).toBeNull();
    expect(parseCallGraph('x')).toBeNull();
    expect(parseCallGraph({})).toEqual({ nodes: [], edges: [] });
  });
});

describe('buildRenderModel', () => {
  it('produces message steps with invoked tool calls and result flags', () => {
    const steps = buildRenderModel(parseCallGraph(RAW) as CallGraph);
    // 3 message nodes (USER, ASSISTANT, TOOL) — tool-call node is nested, not a step
    expect(steps.length).toBe(3);
    const assistant = steps.find((s) => s.node.kind === 'ASSISTANT')!;
    expect(assistant.toolCalls.length).toBe(1);
    expect(assistant.toolCalls[0]!.node.label).toBe('get_weather');
    expect(assistant.toolCalls[0]!.hasResult).toBe(true);
    // user step has no tool calls
    expect(steps.find((s) => s.node.kind === 'USER')!.toolCalls.length).toBe(0);
  });

  it('marks tool calls without a result edge as hasResult=false', () => {
    const noResult: CallGraph = {
      nodes: [
        { id: 'm0', kind: 'ASSISTANT', label: 'a' },
        { id: 'm0_tc0', kind: 'TOOL_CALL', label: 'search' },
      ],
      edges: [{ from: 'm0', to: 'm0_tc0', kind: 'INVOKES' }],
    };
    const steps = buildRenderModel(noResult);
    expect(steps[0]!.toolCalls[0]!.hasResult).toBe(false);
  });
});

describe('toMermaid', () => {
  it('emits a flowchart with opaque node ids, encoded labels and labelled edges', () => {
    const mermaid = toMermaid(parseCallGraph(RAW) as CallGraph);
    expect(mermaid.split('\n')).toEqual([
      'flowchart TD',
      '  n0["USER#58; weather in paris#63;"]',
      '  n1["ASSISTANT#58; ASSISTANT"]',
      '  n2(["get#95;weather"])',
      '  n3["TOOL#58; TOOL"]',
      '  n0 -->|NEXT| n1',
      '  n1 -->|NEXT| n3',
      '  n1 -->|INVOKES| n2',
      '  n2 -->|RESULT| n3',
    ]);
  });

  it('keeps server node ids and edge kinds out of the Mermaid source', () => {
    const mermaid = toMermaid({
      nodes: [
        { id: 'a["x"] --> b\nclick a href "https://evil.example"', kind: 'USER', label: 'hi' },
        { id: 'b', kind: 'TOOL_CALL', label: 'tool' },
        { id: 'b', kind: 'TOOL_CALL', label: 'duplicate id' },
      ],
      edges: [
        { from: 'a["x"] --> b\nclick a href "https://evil.example"', to: 'b', kind: '%%{init:{}}%% <a>' },
        { from: 'b', to: 'missing', kind: 'NEXT' },
        { from: 'b', to: 'b', kind: ' ' },
      ],
    });
    expect(mermaid.split('\n')).toEqual([
      'flowchart TD',
      '  n0["USER#58; hi"]',
      '  n1(["tool"])',
      '  n0 -->|#37;#37;#123;init#58;#123;#125;#125;#37;#37; #60;a#62;| n1',
      '  n1 --> n1',
    ]);
  });

  it('cuts a long label to 60 code points ending in an ellipsis before encoding it', () => {
    const mermaid = toMermaid({
      nodes: [
        { id: 't0', kind: 'TOOL_CALL', label: `${'x'.repeat(58)}🚀<tail` },
        { id: 't1', kind: 'TOOL_CALL', label: `${'x'.repeat(58)}🚀` },
      ],
      edges: [],
    });
    expect(mermaid).toContain(`n0(["${'x'.repeat(58)}#128640;#8230;"])`);
    expect(mermaid).toContain(`n1(["${'x'.repeat(58)}#128640;"])`);
  });

  it('produces source Mermaid can parse even with special characters in labels', async () => {
    // Regression: an unquoted tool-call stadium `([search(location)])` made
    // Mermaid throw a parse error, so the Sessions graph fell back to source.
    mermaidLib.initialize({ startOnLoad: false, securityLevel: 'strict' });
    const adversarial: CallGraph = {
      nodes: [
        { id: 'm0', kind: 'USER', label: 'What is the weather in Paris (today)?' },
        { id: 'm1', kind: 'ASSISTANT', label: 'It is 18°C — sunny [confirmed]' },
        { id: 'm1_tc0', kind: 'TOOL_CALL', label: 'search(location, units="metric")' },
        { id: 'm2', kind: 'TOOL', label: 'result: {"temp": 18}' },
      ],
      edges: [
        { from: 'm0', to: 'm1', kind: 'NEXT' },
        { from: 'm1', to: 'm1_tc0', kind: 'INVOKES' },
        { from: 'm1_tc0', to: 'm2', kind: 'RESULT' },
      ],
    };
    await expect(mermaidLib.parse(toMermaid(adversarial))).resolves.toBeTruthy();
  });
});
