import { describe, it, expect, beforeAll } from 'vitest';
import { toMermaid, type CallGraph } from '../lib/callGraph';
import { buildScenarioGraphModel, toScenarioMermaid } from '../lib/scenarioGraph';
import { mermaidConfig, svgHasUnsafeContent } from '../lib/mermaidText';

/**
 * REAL, UNMOCKED contract test against the *installed* mermaid library.
 *
 * Unlike AgentRunGraph.test.tsx / ScenarioPanel.test.tsx — which `vi.mock('mermaid')`
 * and assert against a hand-written fake SVG, so they pass identically whether
 * mermaid is present, absent, or has changed its API — this suite imports the
 * real library and actually renders. It exists to give genuine confidence that a
 * mermaid upgrade (e.g. 11 -> 12) did not break the two things the dashboard
 * relies on:
 *   1. that the exact diagram source the app emits still parses and renders to a
 *      structurally-correct SVG (nodes/edges present, not just a `<svg` prefix), and
 *   2. that the SVG the dashboard injects via dangerouslySetInnerHTML is INERT
 *      end-to-end for hostile label content — no `<script>`, no `on*` handler, no
 *      `javascript:` URL survives the app-builder + mermaid render pipeline.
 *
 * What (2) does NOT claim: that `securityLevel: 'strict'` does the neutralising. The
 * app's `encodeMermaidText` passes every character other than a letter, digit or space
 * as a `#<code point>;` entity code, so Mermaid never parses captured text as syntax;
 * these assertions would pass with strict relaxed. The guard against relaxing it is the
 * `securityLevel === 'strict'` assertion in the (mocked) AgentRunGraph and ScenarioPanel
 * tests. The two cover different things and both are needed.
 *
 * The diagram sources are produced by the app's OWN builders (`toMermaid`,
 * `toScenarioMermaid`) — the identical functions the components feed to
 * `mermaid.render` — so the test tracks the app rather than a hand-copied sample.
 *
 * FAIL-CLOSED: there is deliberately NO environment guard, `skipIf`, `try/catch`,
 * or `assumeTrue` anywhere in this file. If mermaid is missing, fails to load, or
 * errors, the `await import('mermaid')` / `mermaid.render(...)` throws and the test
 * FAILS. A test that skips when the library is broken would recreate the exact
 * false-green this suite is here to remove.
 *
 * VERSION-AGNOSTIC: assertions target behaviour and structure (element counts,
 * class names mermaid has used across major versions, presence of label text and
 * the absence of active content) — never raw-SVG snapshots or version strings —
 * so the suite keeps passing across legitimate upgrades while still catching real
 * breakage.
 */

/**
 * jsdom implements the SVG DOM but NOT its layout/measurement primitives
 * (`getBBox`, `getComputedTextLength`), which mermaid needs to size nodes. This
 * provides plausible, text-length-derived boxes so mermaid's layout maths produce
 * finite geometry. This is NOT a mermaid mock — mermaid itself is the real,
 * installed library; we are only completing the DOM environment jsdom leaves
 * incomplete. What makes the output inert (the app's label encoding, and Mermaid 13's
 * own escaping and link-URL check) does not depend on these measurements.
 */
beforeAll(() => {
  const proto = (globalThis as unknown as { SVGElement?: { prototype: Record<string, unknown> } })
    .SVGElement?.prototype;
  if (proto) {
    if (typeof proto.getBBox !== 'function') {
      proto.getBBox = function (this: { textContent?: string | null }) {
        const text = (this.textContent ?? '').length;
        return { x: 0, y: 0, width: Math.max(text * 8, 16), height: 18 };
      };
    }
    if (typeof proto.getComputedTextLength !== 'function') {
      proto.getComputedTextLength = function (this: { textContent?: string | null }) {
        return (this.textContent ?? '').length * 8;
      };
    }
  }
});

/** Import + initialise the real mermaid with the SAME config the components use. */
async function realMermaid(theme: 'default' | 'dark' = 'default') {
  const mermaid = (await import('mermaid')).default;
  mermaid.initialize({ startOnLoad: false, securityLevel: 'strict', theme });
  return mermaid;
}

function parseSvg(svg: string): Document {
  const doc = new DOMParser().parseFromString(svg, 'image/svg+xml');
  // A malformed SVG would surface as a <parsererror> element rather than throw.
  expect(doc.querySelector('parsererror')).toBeNull();
  return doc;
}

/**
 * Assert the diagram node whose `data-id` is `id` draws exactly `expected`.
 * Mermaid 13 wraps a long label into one `<tspan>` per line, dropping the space it
 * broke at (if any), so the lines must rebuild `expected` with at most one space
 * between each pair and nothing else added, lost or reordered.
 */
function expectNodeLabel(doc: Document, id: string, expected: string): void {
  const node = doc.querySelector(`.node[data-id="${id}"]`);
  expect(node).not.toBeNull();
  const tspans = Array.from(node!.querySelectorAll('tspan')).map((t) => t.textContent ?? '');
  const lines = tspans.length > 0 ? tspans : [(node!.textContent ?? '').trim()];
  const escape = (text: string) => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  expect(expected).toMatch(new RegExp(`^${lines.map(escape).join(' ?')}$`));
}

/**
 * Assert the rendered SVG carries NO active/executable content. This is the
 * load-bearing sanitisation check: script elements, `on*` event-handler
 * attributes and `javascript:` URLs must all be gone. We inspect the parsed DOM
 * (attributes, not substrings) so harmless label TEXT that merely mentions
 * "onerror" or "javascript:" does not trip a false positive — only a real
 * event-handler attribute or javascript: URL value fails.
 */
function assertNoActiveContent(svg: string): void {
  // A literal `<script` tag can never be legitimate output — escaped user text
  // would appear as `&lt;script&gt;`, so this substring check is safe.
  expect(/<script[\s/>]/i.test(svg)).toBe(false);

  const doc = parseSvg(svg);
  expect(doc.querySelectorAll('script').length).toBe(0);

  const offendingOnAttrs: string[] = [];
  const offendingJsUrls: string[] = [];
  doc.querySelectorAll('*').forEach((el) => {
    for (const attr of Array.from(el.attributes)) {
      if (/^on/i.test(attr.name)) offendingOnAttrs.push(`${el.tagName}@${attr.name}`);
      if (/javascript:/i.test(attr.value)) offendingJsUrls.push(`${el.tagName}@${attr.name}`);
    }
  });
  expect(offendingOnAttrs).toEqual([]);
  expect(offendingJsUrls).toEqual([]);
}

// These import and drive the REAL mermaid bundle rather than a mock, which is the
// point of the file — but it is hundreds of kB, and under a full-suite run it loads
// while ~200 other test files compete for the same workers. The global 20s timeout
// (vitest.config.ts) is sized for ordinary tests and this one has timed out under
// that contention while passing in ~1s on its own. The timeout is raised rather
// than the load mocked: what is being asserted here is a RENDER CONTRACT against
// the installed library, not how fast it loads, so a clock is the wrong constraint
// and a mock would delete the only thing the file proves.
describe('mermaid render contract (real, unmocked installed library)', { timeout: 60000 }, () => {
  it('loads the real mermaid library and renders a genuine SVG (fail-closed)', async () => {
    const mermaid = await realMermaid();
    // These prove we have the real library, not a stand-in: an accidental mock
    // would not expose both callable API functions.
    expect(typeof mermaid.render).toBe('function');
    expect(typeof mermaid.initialize).toBe('function');

    const { svg } = await mermaid.render('contract-smoke', 'flowchart TD\n  a["hi"] --> b["there"]');
    const doc = parseSvg(svg);
    expect(doc.querySelector('svg')).not.toBeNull();
    // Structural, not prefix-only: the two nodes actually made it into the SVG.
    expect(doc.querySelectorAll('.node').length).toBe(2);
  });

  it('renders the AgentRunGraph flowchart source: node shapes, all edge kinds, labels', async () => {
    const mermaid = await realMermaid();
    // Exercises every feature the app's flowchart emits: rounded-rect message
    // nodes, a stadium TOOL_CALL node, and NEXT / INVOKES / RESULT edge labels.
    const graph: CallGraph = {
      nodes: [
        { id: 'm0', kind: 'USER', label: 'what is the weather in London?' },
        { id: 'm1', kind: 'ASSISTANT', label: 'let me check that for you' },
        { id: 't0', kind: 'TOOL_CALL', label: 'get_weather(location)' },
      ],
      edges: [
        { from: 'm0', to: 'm1', kind: 'NEXT' },
        { from: 'm1', to: 't0', kind: 'INVOKES' },
        { from: 't0', to: 'm1', kind: 'RESULT' },
      ],
    };
    const source = toMermaid(graph);
    expect(source.startsWith('flowchart TD')).toBe(true);

    const { svg } = await mermaid.render('contract-flowchart', source);
    const doc = parseSvg(svg);

    // Every node is laid out and present (not merely a valid <svg> wrapper).
    const nodes = Array.from(doc.querySelectorAll('.node'));
    expect(nodes.length).toBe(graph.nodes.length);
    // Each rendered node carries, in `data-id`, the opaque id `toMermaid` gave it
    // (`n<index>`; mermaid 13 puts no `id` attribute on node groups).
    expect(nodes.map((n) => n.getAttribute('data-id')).sort()).toEqual(['n0', 'n1', 'n2']);
    // Every edge is drawn.
    expect(doc.querySelectorAll('.edgePath, .flowchart-link').length).toBe(graph.edges.length);
    // Edge-kind labels survive into the diagram.
    for (const kind of ['NEXT', 'INVOKES', 'RESULT']) {
      expect(svg).toContain(kind);
    }
    // Each node draws its full label (including parens from a tool signature).
    expectNodeLabel(doc, 'n2', 'get_weather(location)');
    expectNodeLabel(doc, 'n0', 'USER: what is the weather in London?');
    expectNodeLabel(doc, 'n1', 'ASSISTANT: let me check that for you');
  });

  it('renders the ScenarioPanel stateDiagram source: states, transitions, current-state highlight', async () => {
    const mermaid = await realMermaid();
    const model = buildScenarioGraphModel(
      ['awaiting payment', 'paid', 'shipped'],
      [
        { from: 'awaiting payment', to: 'paid' },
        { from: 'paid', to: 'shipped' },
      ],
      'paid',
    );
    const source = toScenarioMermaid(model);
    expect(source.startsWith('stateDiagram-v2')).toBe(true);

    const { svg } = await mermaid.render('contract-state', source);
    const doc = parseSvg(svg);

    // Exactly one rendered node per observed state. The count is keyed off the
    // state LABEL TEXT, not a class name, so (a) the `[*]` initial marker — which
    // carries no state label — cannot inflate it, meaning a dropped/under-rendered
    // state brings the count below states.length and fails, and (b) a mermaid class
    // rename cannot make it silently pass (it would return 0 nodes and fail loudly).
    // A prior `>= (.statediagram-state, .node)` form was a no-op here: the marker
    // made the union N+1, so losing a state still satisfied `>= N`.
    const stateLabelNodes = Array.from(doc.querySelectorAll('.node, .statediagram-state')).filter(
      (node) => model.states.some((state) => (node.textContent ?? '').includes(state)),
    );
    expect(stateLabelNodes.length).toBe(model.states.length);
    // And each specific state's label is present in the SVG.
    for (const label of ['awaiting payment', 'paid', 'shipped']) {
      expect(svg).toContain(label);
    }
    // Transitions are drawn as edges (the 2 transitions + the [*] initial marker).
    expect(doc.querySelectorAll('.edge, .transition').length).toBeGreaterThanOrEqual(
      model.transitions.length,
    );
    // The live current-state highlight (classDef `current` + its fill) is applied.
    expect(svg).toContain('current');
    expect(svg).toContain('#1976d2');
  });

  it('renders the app diagrams in both light and dark themes', async () => {
    const graph: CallGraph = {
      nodes: [
        { id: 'm0', kind: 'USER', label: 'hello' },
        { id: 't0', kind: 'TOOL_CALL', label: 'lookup(x)' },
      ],
      edges: [{ from: 'm0', to: 't0', kind: 'INVOKES' }],
    };
    for (const theme of ['default', 'dark'] as const) {
      const mermaid = await realMermaid(theme);
      const { svg } = await mermaid.render(`contract-theme-${theme}`, toMermaid(graph));
      expect(parseSvg(svg).querySelectorAll('.node').length).toBe(2);
    }
  });

  describe('injected SVG is inert for hostile label content', () => {
    // NOTE: `<img src=...>` and `<svg onload=...>` payloads are intentionally
    // absent — they wedge *jsdom itself* (its handling of an <img> resource / an
    // <svg> element), which is a jsdom limitation, NOT mermaid behaviour, and has
    // nothing to do with whether the rendered SVG is inert. The `on*`-event-handler
    // and `javascript:`-URL paths are exercised in full below via tags that jsdom
    // renders without hanging (`<span onerror>`, `<p onload>`, `<div onclick>`,
    // `<a href=javascript:>`, `<script>`).
    const hostileLabels: Array<[string, string]> = [
      ['script tag', '<script>alert(1)</script>'],
      ['quote-break then script', '"><script>alert(document.cookie)</script>'],
      ['onerror handler', '<span onerror=alert(1)>x</span>'],
      ['onload handler', '<p onload=alert(1)>x</p>'],
      ['onclick handler', '<div onclick=alert(1)>x</div>'],
      ['onmouseover handler', '<b onmouseover=alert(1)>hi</b>'],
      ['javascript: url in href', '<a href="javascript:alert(1)">x</a>'],
      ['javascript: bare url', 'javascript:alert(1)'],
      ['angle brackets', '<b>bold</b> & <i>italic</i>'],
    ];

    it.each(hostileLabels)(
      'flowchart: neutralises %s fed through the real toMermaid source',
      async (_name, payload) => {
        const mermaid = await realMermaid();
        // Hostile content flows through the app's REAL source builder, exactly as
        // a malicious tool name or message would in production.
        const source = toMermaid({
          nodes: [
            { id: 'a', kind: 'USER', label: payload },
            { id: 'b', kind: 'TOOL_CALL', label: payload },
          ],
          edges: [{ from: 'a', to: 'b', kind: 'INVOKES' }],
        });
        const { svg } = await mermaid.render(`contract-xss-flow-${_name.replace(/\W+/g, '')}`, source);
        // Sanitisation must not have swallowed the whole render — the diagram
        // still exists...
        expect(svg).toContain('<svg');
        // ...but carries no executable content.
        assertNoActiveContent(svg);
      },
    );

    it.each(hostileLabels)(
      'stateDiagram: neutralises %s fed through the real toScenarioMermaid source',
      async (_name, payload) => {
        const mermaid = await realMermaid();
        const model = buildScenarioGraphModel(
          [payload, 'safe next state'],
          [{ from: payload, to: 'safe next state' }],
          payload,
        );
        const source = toScenarioMermaid(model);
        const { svg } = await mermaid.render(`contract-xss-state-${_name.replace(/\W+/g, '')}`, source);
        expect(svg).toContain('<svg');
        assertNoActiveContent(svg);
      },
    );
  });

  describe('captured text is drawn as text, never as markup, links or settings', () => {
    // Each payload is drawn beside a node whose text tries to make every label Markdown.
    const MARKDOWN_ON = "%%{init:{'markdownAlwaysOn':true}}%%";
    const payloads: Array<[string, string]> = [
      ['a backtick Markdown link', '`[x](https://evil.example/bt2)`'],
      ['backtick bold', '`**bold**`'],
      ['a Markdown link', '[click](https://evil.example/m1)'],
      ['a directive followed by a link', "%%{init:{'markdownAlwaysOn':true}}%%[x](https://e.co/a)"],
      ['a theme directive', "%%{init:{'theme':'forest'}}%% hi"],
      ['a font directive', "%%{init:{'fontFamily':'Comic Sans MS'}}%%"],
      ['a theme-variable directive', "%%{init:{'themeVariables':{'mainBkg':'red'}}}%%"],
      ['HTML tags and quotes', '<a href="https://evil.example/h">x</a> <b>b</b> "q"'],
      ['Markdown emphasis', '**b** _i_ `code`'],
      ['a Markdown list and quote', '- x > y'],
      ['pre-encoded entities', '#lt;b#gt; &#60;b #91;x#93; &amp;'],
    ];

    /** The `--_name:value` theme variables on the root `<svg>`. */
    function themeVariables(svg: string): string[] {
      const style = parseSvg(svg).documentElement.getAttribute('style') ?? '';
      return style.split(';').filter((decl) => decl.trim().startsWith('--'));
    }

    function assertDrawnAsText(svg: string): void {
      const doc = parseSvg(svg);
      expect(doc.querySelectorAll('a, image, foreignObject').length).toBe(0);
      const styled = doc.querySelectorAll(
        '[font-weight="bold"], [font-style="italic"], [font-family*="mono"], b, i, strong, em, code',
      );
      expect(styled.length).toBe(0);
      expect(svgHasUnsafeContent(svg)).toBe(false);
    }

    const expected = (text: string) => Array.from(text.replace(/\s+/g, ' ').trim()).slice(0, 60).join('');

    it.each(payloads)('flowchart: draws %s exactly as captured', async (name, payload) => {
      const mermaid = await realMermaid();
      const clean = await mermaid.render('contract-clean-flow', toMermaid({
        nodes: [{ id: 'a', kind: 'USER', label: 'hello' }, { id: 'b', kind: 'TOOL_CALL', label: 'tool' }],
        edges: [{ from: 'a', to: 'b', kind: 'INVOKES' }],
      }));
      const source = toMermaid({
        nodes: [
          { id: 'a', kind: 'USER', label: MARKDOWN_ON },
          { id: 'b', kind: 'TOOL_CALL', label: payload },
        ],
        edges: [{ from: 'a', to: 'b', kind: 'INVOKES' }],
      });
      const { svg } = await mermaid.render(`contract-text-flow-${name.replace(/\W+/g, '')}`, source);
      assertDrawnAsText(svg);
      expect(themeVariables(svg)).toEqual(themeVariables(clean.svg));
      const doc = parseSvg(svg);
      expectNodeLabel(doc, 'n0', expected(`USER: ${MARKDOWN_ON}`));
      expectNodeLabel(doc, 'n1', expected(payload));
    });

    it.each(payloads)('stateDiagram: draws %s exactly as captured', async (name, payload) => {
      const mermaid = await realMermaid();
      const clean = await mermaid.render(
        'contract-clean-state',
        toScenarioMermaid(buildScenarioGraphModel(['one', 'two'], [{ from: 'one', to: 'two' }], 'two')),
      );
      const model = buildScenarioGraphModel([MARKDOWN_ON, payload], [{ from: MARKDOWN_ON, to: payload }], payload);
      const { svg } = await mermaid.render(
        `contract-text-state-${name.replace(/\W+/g, '')}`,
        toScenarioMermaid(model),
      );
      assertDrawnAsText(svg);
      expect(themeVariables(svg)).toEqual(themeVariables(clean.svg));
      const doc = parseSvg(svg);
      expectNodeLabel(doc, 's0', expected(payload));
      expectNodeLabel(doc, 's1', expected(MARKDOWN_ON));
    });

    it('stateDiagram: draws states named like Mermaid keywords', async () => {
      const mermaid = await realMermaid();
      const names = ['note', 'classDef', 'click', 'direction', 'end'];
      const model = buildScenarioGraphModel(names, [{ from: 'note', to: 'end' }], 'click');
      const doc = parseSvg((await mermaid.render('contract-keywords', toScenarioMermaid(model))).svg);
      model.states.forEach((state, index) => expectNodeLabel(doc, `s${index}`, state));
    });

    it('stateDiagram: gives two long names that cut to the same text different labels', async () => {
      const mermaid = await realMermaid();
      const base = 'payment for customer account 00012345 on invoice 2026 12 is ';
      const model = buildScenarioGraphModel([`${base}APPROVED`, `${base}NOT APPROVED`], [], `${base}APPROVED`);
      const doc = parseSvg((await mermaid.render('contract-duplicate-cut', toScenarioMermaid(model))).svg);
      const labels = ['s0', 's1'].map((id) => doc.querySelector(`.node[data-id="${id}"]`)?.textContent ?? '');
      expect(labels[0]).not.toEqual(labels[1]);
      expect(labels[1]).toMatch(/\(2\)$/);
    });

    // Other scripts and emoji must read correctly and wrap inside a normal-sized node.
    const international: Array<[string, string]> = [
      ['Cyrillic', 'Привет мир как дела сегодня у вас'],
      ['Chinese without spaces', '你好世界这是一个很长的中文标签没有空格的文本'],
      ['Arabic', 'مرحبا بالعالم كيف حالك اليوم'],
      ['Japanese', 'こんにちは世界'],
      ['accents', 'Crème brûlée à la café'],
      ['emoji', '🚀 launch 👍🏽 done ✅'],
      ['a joined emoji', '👨\u200D👩\u200D👧 family'],
    ];

    it.each(international)('flowchart and stateDiagram: draw %s correctly', async (name, label) => {
      const mermaid = await realMermaid();
      const flow = parseSvg((await mermaid.render(`contract-intl-flow-${name.replace(/\W+/g, '')}`, toMermaid({
        nodes: [{ id: 'a', kind: 'TOOL_CALL', label }],
        edges: [],
      }))).svg);
      expectNodeLabel(flow, 'n0', label);
      const state = parseSvg((await mermaid.render(
        `contract-intl-state-${name.replace(/\W+/g, '')}`,
        toScenarioMermaid(buildScenarioGraphModel([label], [], label)),
      )).svg);
      expectNodeLabel(state, 's0', label);
      for (const doc of [flow, state]) {
        const node = doc.querySelector('.node[data-id="n0"], .node[data-id="s0"]')!;
        expect(node.querySelectorAll('tspan').length).toBeLessThanOrEqual(3);
        expect(Number(node.querySelector('rect')?.getAttribute('width') ?? '0')).toBeLessThanOrEqual(260);
      }
    });
  });

  describe('long agent runs fit within the size limit', () => {
    // The server cuts each message label to 40 code points plus an ellipsis.
    const japanese = 'エージェントは東京の天気を調べてから、結果を要約して返信します。追加で確認したい'.slice(0, 40) + '\u2026';
    function japaneseRun(messages: number): CallGraph {
      const nodes = Array.from({ length: messages }, (_, i) => ({
        id: `m${i}`,
        kind: i % 2 === 0 ? 'USER' : 'ASSISTANT',
        label: `${i} ${japanese}`,
      }));
      const edges = nodes.slice(1).map((node, i) => ({ from: `m${i}`, to: node.id, kind: 'NEXT' }));
      return { nodes, edges };
    }

    it('renders a 200-message Japanese run that is over Mermaid\'s default limit', async () => {
      const source = toMermaid(japaneseRun(200));
      expect(source.length).toBeGreaterThan(50000);
      const mermaid = (await import('mermaid')).default;
      mermaid.initialize({ startOnLoad: false, securityLevel: 'strict', theme: 'default' });
      await expect(mermaid.render('contract-size-default', source)).rejects.toThrow(/over the limit/);

      mermaid.initialize(mermaidConfig('default', source));
      const started = performance.now();
      const { svg } = await mermaid.render('contract-size-japanese', source);
      const elapsed = performance.now() - started;
      const doc = parseSvg(svg);
      expect(doc.querySelectorAll('.node').length).toBe(200);
      expectNodeLabel(doc, 'n199', `ASSISTANT: 199 ${japanese}`);
      expect(svgHasUnsafeContent(svg)).toBe(false);
      // Recorded for the report; jsdom has no canvas, so browser timing differs.
      console.info(`200-message Japanese run: ${source.length} chars, rendered in ${Math.round(elapsed)} ms`);
    });

    it('ignores a maxTextSize directive in the diagram text', async () => {
      const source = toMermaid(japaneseRun(20));
      const mermaid = (await import('mermaid')).default;
      mermaid.initialize(mermaidConfig('default', source));
      const { svg } = await mermaid.render('contract-size-directive', `%%{init:{'maxTextSize':100}}%%\n${source}`);
      expect(parseSvg(svg).querySelectorAll('.node').length).toBe(20);
    });
  });
});
