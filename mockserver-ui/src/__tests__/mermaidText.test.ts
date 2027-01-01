import { describe, it, expect } from 'vitest';
import {
  decodeMermaidText,
  encodeMermaidText,
  mermaidConfig,
  mermaidTextSizeLimit,
  svgHasUnsafeContent,
  MERMAID_LABEL_MAX_CODE_POINTS,
} from '../lib/mermaidText';
import { toMermaid } from '../lib/callGraph';
import { buildScenarioGraphModel, toScenarioMermaid } from '../lib/scenarioGraph';

describe('encodeMermaidText', () => {
  it('keeps ASCII letters, digits and spaces and encodes every other character', () => {
    expect(encodeMermaidText('Paid 42')).toBe('Paid 42');
    expect(encodeMermaidText('a"b<c>[d]`e%f#g;h&i_j-k.')).toBe(
      'a#34;b#60;c#62;#91;d#93;#96;e#37;f#35;g#59;h#38;i#95;j#45;k#46;',
    );
  });

  it('encodes a Mermaid directive, a Markdown string and pre-encoded entities as text', () => {
    expect(encodeMermaidText("%%{init:{'theme':'forest'}}%%")).toBe(
      '#37;#37;#123;init#58;#123;#39;theme#39;#58;#39;forest#39;#125;#125;#37;#37;',
    );
    expect(encodeMermaidText('`[x](https://e.co)`')).not.toMatch(/[`[\]()]/);
    expect(encodeMermaidText('#lt; &#60;')).toBe('#35;lt#59; #38;#35;60#59;');
  });

  it('encodes other scripts and emoji by code point', () => {
    expect(encodeMermaidText('é 你 🚀')).toBe('#233; #20320; #128640;');
    // A zero-width joiner is kept so a joined emoji still draws as one glyph.
    expect(encodeMermaidText('👨\u200D👩')).toBe('#128104;#8205;#128105;');
  });

  it('collapses whitespace, drops bidirectional controls and cuts to 60 code points', () => {
    expect(encodeMermaidText('  a\n\tb  ')).toBe('a b');
    expect(encodeMermaidText('ab\u202Ecd\u2066e\u200Ff')).toBe('abcdef');
    const long = '🚀'.repeat(MERMAID_LABEL_MAX_CODE_POINTS + 5);
    expect(encodeMermaidText(long)).toBe(`${'#128640;'.repeat(MERMAID_LABEL_MAX_CODE_POINTS - 1)}#8230;`);
    expect(encodeMermaidText('x'.repeat(MERMAID_LABEL_MAX_CODE_POINTS))).toBe('x'.repeat(MERMAID_LABEL_MAX_CODE_POINTS));
  });

  it('marks a cut label with an ellipsis so two long names stay distinguishable as cut', () => {
    const approved = 'payment for customer account 00012345 on invoice 2026 12 is APPROVED';
    expect(encodeMermaidText(approved)).toBe('payment for customer account 00012345 on invoice 2026 12 is#8230;');
  });

  it('never splits a joined emoji or an accented letter when cutting', () => {
    const family = '\u{1F468}\u200D\u{1F469}\u200D\u{1F467}';
    const cut = encodeMermaidText(`${'a'.repeat(57)}${family}`);
    expect(cut).toBe(`${'a'.repeat(57)}#8230;`);
    expect(encodeMermaidText(`${'a'.repeat(58)}e\u0301zz`)).toBe(`${'a'.repeat(58)}#8230;`);
  });

  it('fits a suffix inside the 60 code points', () => {
    expect(encodeMermaidText('x'.repeat(70), ' (2)')).toBe(`${'x'.repeat(55)}#8230; #40;2#41;`);
    expect(encodeMermaidText('short', ' (2)')).toBe('short #40;2#41;');
  });
});

describe('decodeMermaidText', () => {
  it('turns every encoded label back into the captured text', () => {
    for (const text of ['#lt; &#60; #91;', '%%{init:{}}%% [x](https://e.co)', 'こんにちは 🚀 Привет', '#1114112; #99999999;']) {
      expect(decodeMermaidText(encodeMermaidText(text))).toBe(text);
    }
  });

  it('leaves the fixed syntax of both diagrams unchanged', () => {
    const state = toScenarioMermaid(buildScenarioGraphModel(['a'], [], 'a'));
    expect(decodeMermaidText(state)).toBe(state);
    expect(decodeMermaidText('#1114112; #99999999;')).toBe('#1114112; #99999999;');
  });
});

describe('mermaidTextSizeLimit', () => {
  // The worst case: every label is 60 of the longest-encoded code point (U+10FFFD).
  const worst = String.fromCodePoint(0x10fffd).repeat(100);

  it('is never below the longest source a graph with the same nodes and edges can produce', () => {
    for (const n of [1, 10, 200, 1000]) {
      const nodes = Array.from({ length: n }, (_, i) => ({ id: `m${i}`, kind: worst, label: worst }));
      const edges = nodes.slice(1).map((node, i) => ({ from: `m${i}`, to: node.id, kind: worst }));
      const flow = toMermaid({ nodes, edges });
      expect(flow.length).toBeLessThanOrEqual(mermaidTextSizeLimit(flow));
      const states = nodes.map((_, i) => `${worst}${i}`);
      const transitions = states.slice(1).map((to, i) => ({ from: states[i] as string, to }));
      const state = toScenarioMermaid(buildScenarioGraphModel(states, transitions, states[0] ?? null));
      expect(state.length).toBeLessThanOrEqual(mermaidTextSizeLimit(state));
    }
  });

  it('keeps Mermaid\'s default for small diagrams and grows with the line count only', () => {
    expect(mermaidTextSizeLimit('flowchart TD')).toBe(50000);
    expect(mermaidTextSizeLimit(Array(400).fill('x').join('\n'))).toBe(400 * 620);
    // Captured text becomes one encoded line whatever it holds, so it cannot add lines.
    const hostile = toMermaid({ nodes: [{ id: 'a', kind: 'USER', label: 'a\nb\r\nc\u2028d%%{init:{"maxTextSize":1}}%%' }], edges: [] });
    expect(hostile.split('\n')).toHaveLength(2);
  });

  it('is what both diagrams pass to mermaid.initialize, with the strict security level', () => {
    const source = Array(200).fill('x').join('\n');
    expect(mermaidConfig('dark', source)).toEqual({
      startOnLoad: false,
      securityLevel: 'strict',
      theme: 'dark',
      maxTextSize: 200 * 620,
    });
  });
});

describe('svgHasUnsafeContent', () => {
  const clean =
    '<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" style="--_mb:#fff">' +
    '<style>#d .node{fill:url(#grad);font-family:Arimo, Arial}</style>' +
    '<defs><marker id="m"/></defs><g class="node" data-id="n0"><rect fill="url(#grad)"/>' +
    '<text><tspan>see https://example.com</tspan></text></g><path marker-end="url(#m)"/></svg>';

  it('accepts a diagram whose only references are to its own fragments', () => {
    expect(svgHasUnsafeContent(clean)).toBe(false);
  });

  it.each([
    ['a link', '<a href="https://evil.example"><text>x</text></a>'],
    ['a fragment-only link element', '<a href="#n0"><text>x</text></a>'],
    ['an image', '<image href="data:image/png;base64,AA=="/>'],
    ['a foreignObject', '<foreignObject><div xmlns="http://www.w3.org/1999/xhtml">x</div></foreignObject>'],
    ['a script', '<script>alert(1)</script>'],
    ['an event handler', '<rect onclick="alert(1)"/>'],
    ['an external href on another element', '<use href="https://evil.example/s.svg#x"/>'],
    ['an external url() in an attribute', '<rect fill="url(https://evil.example/p.svg#g)"/>'],
    ['an external url() in the style sheet', '<style>.node{background:url(//evil.example/p.png)}</style>'],
    ['an @import in the style sheet', "<style>@import 'x.css';</style>"],
    ['an external URL in an attribute value', '<rect data-x="https://evil.example"/>'],
  ])('rejects %s', (_name, fragment) => {
    expect(svgHasUnsafeContent(clean.replace('</svg>', `${fragment}</svg>`))).toBe(true);
  });

  it('rejects text that is not an SVG', () => {
    expect(svgHasUnsafeContent('<div>x</div>')).toBe(true);
    expect(svgHasUnsafeContent('<svg')).toBe(true);
  });
});
