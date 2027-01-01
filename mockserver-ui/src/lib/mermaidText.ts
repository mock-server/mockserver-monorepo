/**
 * Safety helpers shared by the dashboard's two Mermaid diagrams (the agent-run call
 * graph and the scenario state machine). Both draw text captured from traffic or set
 * through the API, and Mermaid reads markup, Markdown and `%%{init}%%` directives in
 * label text, so that text must reach Mermaid only through `encodeMermaidText`.
 */

/** A label never holds more than this many code points, ellipsis included. */
export const MERMAID_LABEL_MAX_CODE_POINTS = 60;

// The longest entity code is `#1114111;` (U+10FFFF), so an encoded label is at most 540 chars.
const MAX_ENCODED_CODE_POINT_LENGTH = '#1114111;'.length;
const MAX_ENCODED_LABEL_LENGTH = MERMAID_LABEL_MAX_CODE_POINTS * MAX_ENCODED_CODE_POINT_LENGTH;
// Fixed syntax on one line is under 80 chars: the longest is the state diagram's
// 73-char `classDef current` line; an edge is two ids, an arrow and `|...|`.
const MAX_LINE_SYNTAX_LENGTH = 80;
const MERMAID_DEFAULT_MAX_TEXT_SIZE = 50000;

// Bidirectional controls can reorder how the rest of the label reads.
const BIDI_CONTROLS = /[\u061C\u200E\u200F\u202A-\u202E\u2066-\u2069]/g;
const KEPT_AS_IS = /^[A-Za-z0-9 ]$/;
const ELLIPSIS = '\u2026';

interface GraphemeSegmenter {
  segment(text: string): Iterable<{ segment: string }>;
}

/** Split text into user-perceived characters, or code points where Intl.Segmenter is missing. */
function graphemes(text: string): string[] {
  const Segmenter = (Intl as unknown as { Segmenter?: new (locale?: string, options?: { granularity: 'grapheme' }) => GraphemeSegmenter }).Segmenter;
  if (!Segmenter) return Array.from(text);
  return Array.from(new Segmenter(undefined, { granularity: 'grapheme' }).segment(text), (s) => s.segment);
}

/** Cut text to `budget` code points without splitting a character; a cut ends with `…`. */
function cutToCodePoints(text: string, budget: number): string {
  if (Array.from(text).length <= budget) return text;
  let kept = '';
  let used = 0;
  for (const g of graphemes(text)) {
    const size = Array.from(g).length;
    if (used + size > budget - 1) break;
    kept += g;
    used += size;
  }
  if (used === 0) kept = Array.from(text).slice(0, budget - 1).join('');
  return kept.trimEnd() + ELLIPSIS;
}

/**
 * Encode text for a Mermaid label. Whitespace runs become one space, bidirectional
 * controls are removed, the text (with any `suffix`) is cut to 60 code points without
 * splitting a character, a cut text ends with `…`, and every character other than an
 * ASCII letter, digit or space is written as Mermaid's `#<code point>;` entity code.
 * Mermaid draws those codes as the original characters but never parses them as
 * syntax, so a quote, bracket, backtick, `%%` or tag in the text cannot change the diagram.
 */
export function encodeMermaidText(text: string, suffix = ''): string {
  const cleaned = text.replace(BIDI_CONTROLS, '').replace(/\s+/g, ' ').trim();
  const cut = cutToCodePoints(cleaned, MERMAID_LABEL_MAX_CODE_POINTS - Array.from(suffix).length) + suffix;
  return Array.from(cut)
    .map((ch) => (KEPT_AS_IS.test(ch) ? ch : `#${ch.codePointAt(0)};`))
    .join('');
}

/**
 * Turn the entity codes `encodeMermaidText` wrote back into characters, for showing a
 * diagram's source to a person. The result is display text only: never pass it to Mermaid.
 */
export function decodeMermaidText(source: string): string {
  return source.replace(/#(\d{1,7});/g, (code, digits: string) => {
    const cp = Number(digits);
    return cp <= 0x10ffff ? String.fromCodePoint(cp) : code;
  });
}

/**
 * The `maxTextSize` for a diagram source built by `toMermaid` or `toScenarioMermaid`.
 * Each line of those sources holds one node, state or edge: fixed syntax plus at most
 * one encoded label. So the longest possible source with this many nodes and edges is
 * lines x (540 + 80); the limit is that worst case, never below Mermaid's default
 * 50,000. It depends only on the line count, and newlines in captured text are
 * collapsed before encoding, so captured text cannot raise it.
 */
export function mermaidTextSizeLimit(source: string): number {
  const lines = source.split('\n').length;
  return Math.max(MERMAID_DEFAULT_MAX_TEXT_SIZE, lines * (MAX_ENCODED_LABEL_LENGTH + MAX_LINE_SYNTAX_LENGTH));
}

/** The `mermaid.initialize` settings both dashboard diagrams use. */
export function mermaidConfig(theme: 'default' | 'dark', source: string) {
  return {
    startOnLoad: false,
    securityLevel: 'strict' as const,
    theme,
    maxTextSize: mermaidTextSizeLimit(source),
  };
}

const EMBEDDING_ELEMENTS = new Set(['a', 'image', 'foreignobject', 'iframe', 'object', 'embed', 'script']);
const URL_ATTRIBUTES = new Set(['href', 'xlink:href', 'src']);

/** True when the text names a URL outside the SVG: `scheme://`, `//host` or a non-fragment `url()`/`@import`. */
function hasExternalReference(text: string): boolean {
  if (/:\/\/|(^|[\s(,'"])\/\//.test(text) || /@import/i.test(text)) return true;
  for (const match of text.matchAll(/url\(\s*(['"]?)([^'")]*)\1\s*\)/gi)) {
    if (!(match[2] ?? '').trim().startsWith('#')) return true;
  }
  return false;
}

/**
 * Whether a rendered Mermaid SVG holds a link, embedded content, an event handler or
 * a reference to anything outside the SVG. The diagrams never draw any of these, so
 * when one appears the caller shows the Mermaid source instead of injecting the SVG.
 * An SVG that cannot be parsed counts as unsafe.
 */
export function svgHasUnsafeContent(svg: string): boolean {
  const doc = new DOMParser().parseFromString(svg, 'image/svg+xml');
  if (doc.querySelector('parsererror') || doc.documentElement.localName !== 'svg') return true;
  for (const el of Array.from(doc.getElementsByTagName('*'))) {
    if (EMBEDDING_ELEMENTS.has(el.localName.toLowerCase())) return true;
    if (el.localName === 'style' && hasExternalReference(el.textContent ?? '')) return true;
    for (const attr of Array.from(el.attributes)) {
      const name = attr.name.toLowerCase();
      if (name === 'xmlns' || name.startsWith('xmlns:')) continue;
      if (name.startsWith('on')) return true;
      if (URL_ATTRIBUTES.has(name) && !attr.value.trim().startsWith('#')) return true;
      if (hasExternalReference(attr.value)) return true;
    }
  }
  return false;
}
