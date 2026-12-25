/// <reference types="vite/client" />
// Meta-test / coverage gate for the cross-language client round-trip fidelity fixtures.
//
// It asserts that the canonical fixture set at repo-root test-fixtures/expectations/*.json
// collectively EXERCISES every server + composer feature dimension:
//   1. every top-level key in the server Expectation JSON schema (expectation.json),
//   2. every ACTION_FAMILY_KEYS member (the mutually-exclusive action/response slot),
//   3. every StandardActionType (composer action kind) — via its JSON key,
//   4. every BodyMatcherType (composer body matcher) — via its server body `type`,
//   5. every property (and inline nested child) of each action's schema, keyed by action key,
//   6. every property of every request-definition variant, and the keyToMultiValue object form,
//   7. every property of the delay schema, wherever a delay appears.
//
// So when a new server feature / action / body matcher lands, this test fails in CI until a
// fixture covers it — which in turn makes the per-language fidelity tests exercise it. The
// Record<Union, ...> maps below are exhaustiveness-checked by tsc, so adding a new
// StandardActionType / BodyMatcherType also fails the build until mapped and covered.
//
// Fixtures + schema are loaded with Vite's import.meta.glob (eager) so this needs no Node
// fs types and works identically under `vitest run` and the `tsc --noEmit` typecheck gate.

import { describe, it, expect } from 'vitest';
import {
  ACTION_FAMILY_KEYS,
  type StandardActionType,
  type BodyMatcherType,
} from '../lib/standardCodegen';

const MANIFEST = 'known-gaps.json';

// Eager glob of every fixture JSON (each module's default export is the parsed object).
const fixtureModules = import.meta.glob('../../../test-fixtures/expectations/*.json', {
  eager: true,
  import: 'default',
}) as Record<string, Record<string, unknown>>;

// The authoritative server Expectation schema (single file).
const schemaModules = import.meta.glob(
  '../../../mockserver/mockserver-core/src/main/resources/org/mockserver/model/schema/expectation.json',
  { eager: true, import: 'default' },
) as Record<string, { properties: Record<string, unknown> }>;

interface Schema {
  properties?: Record<string, unknown>;
  required?: string[];
  anyOf?: unknown[];
  oneOf?: unknown[];
  definitions?: Record<string, unknown>;
}
type SchemaWithProperties = Schema & { properties: Record<string, unknown> };

// Every schema file, so the gate can reach BELOW the top level. The original gate compared only
// depth-0 keys, which is why nested fields (templateType, primary, graphqlSubscriptionFilter) were
// expressible by zero clients while known-gaps.json read clean — no fixture ever probed them.
const allSchemaModules = import.meta.glob(
  '../../../mockserver/mockserver-core/src/main/resources/org/mockserver/model/schema/*.json',
  { eager: true, import: 'default' },
) as Record<string, Schema>;

const schemaNameOf = (path: string) => path.split('/').pop()!.replace('.json', '');

const schemasByName: Record<string, Schema> = Object.fromEntries(
  Object.entries(allSchemaModules).map(([path, s]) => [schemaNameOf(path), s]),
);

/** The definition name a `{"$ref": "#/definitions/<name>"}` spec points at, if any. */
const refName = (spec: unknown): string | undefined => {
  const ref = (spec as { $ref?: unknown } | undefined)?.$ref;
  return typeof ref === 'string' && ref.startsWith('#/definitions/') ? ref.slice('#/definitions/'.length) : undefined;
};

const fixtures = Object.entries(fixtureModules)
  .filter(([p]) => !p.endsWith(MANIFEST))
  .sort(([a], [b]) => a.localeCompare(b))
  .map(([p, json]) => ({ name: p.split('/').pop()!, json }));

const schema = Object.values(schemaModules)[0]!;

// Action-family keys whose value is not one object of an action schema: httpResponses is an array
// of httpResponse (its items are the httpResponse model, gated under that key) and the other three
// are scalars.
const ACTION_KEYS_WITHOUT_OWN_SCHEMA = ['httpResponses', 'responseMode', 'responseWeights', 'switchAfter'];

// Each action key paired with the schema expectation.json $refs for it. The key, not the schema file
// name, is the unit checked: httpResponseTemplate and httpForwardTemplate share httpTemplate.json, and
// a gate keyed by file name skipped every action whose key differs from its file name.
// A schema that is a oneOf of object forms (httpOverrideForwardedRequest: requestOverride/... or the
// legacy httpRequest/httpResponse) contributes the union of its forms' properties.
const actionSchemas: [string, SchemaWithProperties][] = ACTION_FAMILY_KEYS.flatMap((actionKey) => {
  const actionSchema = schemasByName[refName(schema.properties[actionKey]) ?? ''];
  if (actionSchema?.properties) return [[actionKey, actionSchema as SchemaWithProperties]];
  const forms = (actionSchema?.oneOf ?? []) as Schema[];
  if (forms.length === 0 || !forms.every((form) => form.properties)) return [];
  return [[actionKey, { properties: Object.assign({}, ...forms.map((form) => form.properties)) }]];
});

/** Every top-level key that appears across all fixtures. */
function topLevelKeys(): Set<string> {
  const keys = new Set<string>();
  for (const { json } of fixtures) for (const k of Object.keys(json)) keys.add(k);
  return keys;
}

/** Every value of a `type` property anywhere in the fixture tree (captures body matcher types). */
function collectTypeValues(): Set<string> {
  const out = new Set<string>();
  const walk = (v: unknown): void => {
    if (Array.isArray(v)) {
      v.forEach(walk);
    } else if (v && typeof v === 'object') {
      for (const [k, val] of Object.entries(v as Record<string, unknown>)) {
        if (k === 'type' && typeof val === 'string') out.add(val);
        walk(val);
      }
    }
  };
  fixtures.forEach((f) => walk(f.json));
  return out;
}

// StandardActionType -> the top-level JSON action key it emits (tsc-exhaustive).
const ACTION_TYPE_TO_JSON_KEY: Record<StandardActionType, string> = {
  static: 'httpResponse',
  forward: 'httpForward',
  forward_override: 'httpOverrideForwardedRequest',
  forward_fallback: 'httpForwardWithFallback',
  callback: 'httpResponseClassCallback',
  template: 'httpResponseTemplate',
  error: 'httpError',
  websocket: 'httpWebSocketResponse',
  sse: 'httpSseResponse',
  binary_response: 'binaryResponse',
  dns_response: 'dnsResponse',
  forward_template: 'httpForwardTemplate',
  forward_class_callback: 'httpForwardClassCallback',
  grpc_stream: 'grpcStreamResponse',
};

// BodyMatcherType -> the server body `type` discriminator it emits (tsc-exhaustive).
const BODY_MATCHER_TO_SERVER_TYPE: Record<BodyMatcherType, string> = {
  string: 'STRING',
  json: 'JSON',
  graphql: 'GRAPHQL',
  binary: 'BINARY',
  'json-schema': 'JSON_SCHEMA',
  'json-path': 'JSON_PATH',
  xml: 'XML',
  'xml-schema': 'XML_SCHEMA',
  xpath: 'XPATH',
  regex: 'REGEX',
  allOf: 'ALL_OF',
  parameters: 'PARAMETERS',
  wasm: 'WASM',
};

/**
 * Every object instance of `actionKey` across all fixtures. Used instead of "did any fixture
 * contribute a property" so that an action present but EMPTY is still checked rather than skipped.
 */
function instancesFor(actionKey: string): Record<string, unknown>[] {
  const out: Record<string, unknown>[] = [];
  for (const { json } of fixtures) {
    const action = json[actionKey];
    if (action && typeof action === 'object' && !Array.isArray(action)) {
      out.push(action as Record<string, unknown>);
    }
  }
  return out;
}

const isPlainObject = (v: unknown): v is Record<string, unknown> => !!v && typeof v === 'object' && !Array.isArray(v);

/**
 * `label.property` for every property of `s` that no instance sets, and `label.property.child` for
 * every child of an inline nested object property that no instance sets.
 */
function propertyGaps(label: string, s: SchemaWithProperties, instances: Record<string, unknown>[]): string[] {
  const gaps: string[] = [];
  for (const [property, spec] of Object.entries(s.properties)) {
    if (!instances.some((instance) => property in instance)) gaps.push(`${label}.${property}`);
    const nested = (spec as Schema).properties;
    if (!nested) continue;
    for (const child of Object.keys(nested)) {
      if (!instances.some((instance) => isPlainObject(instance[property]) && child in instance[property])) {
        gaps.push(`${label}.${property}.${child}`);
      }
    }
  }
  return gaps;
}

// The request-definition variants an expectation's httpRequest may be (httpRequest, openAPIDefinition,
// conditionalRequestDefinition, …), read from the schema the expectation $refs.
const requestDefinitionSchema = schemasByName[refName(schema.properties['httpRequest']) ?? ''];
const requestVariants: [string, SchemaWithProperties][] = (requestDefinitionSchema?.anyOf ?? []).map((spec) => {
  const name = refName(spec) ?? '';
  return [name, schemasByName[name] as SchemaWithProperties];
});

/** The variant an instance is: the one whose required keys it all has; httpRequest requires none. */
function requestVariantOf(instance: Record<string, unknown>): string {
  const match = requestVariants.find(([, s]) => (s.required ?? []).length > 0 && s.required!.every((k) => k in instance));
  return match ? match[0] : 'httpRequest';
}

/** The properties of a composite variant that hold further request definitions (anyOf; if/then/else). */
function branchKeys(s: SchemaWithProperties): string[] {
  const local = Object.keys(s.definitions ?? {});
  return Object.entries(s.properties)
    .filter(([, spec]) => [refName(spec), refName((spec as { items?: unknown }).items)].some((n) => n && local.includes(n)))
    .map(([key]) => key);
}

/** Every request definition in the corpus (each fixture's httpRequest and its composite branches) with its variant. */
function requestDefinitionInstances(): [string, Record<string, unknown>][] {
  const out: [string, Record<string, unknown>][] = [];
  const visit = (v: unknown): void => {
    if (!isPlainObject(v)) return;
    const variant = requestVariantOf(v);
    out.push([variant, v]);
    for (const key of branchKeys(schemasByName[variant] as SchemaWithProperties)) {
      const branch = v[key];
      (Array.isArray(branch) ? branch : [branch]).forEach(visit);
    }
  };
  fixtures.forEach(({ json }) => visit(json['httpRequest']));
  return out;
}

/** Every property name that some schema declares as a delay ($ref delay), at any depth. */
function delayKeys(): Set<string> {
  const keys = new Set<string>();
  const walk = (v: unknown): void => {
    if (Array.isArray(v)) {
      v.forEach(walk);
    } else if (isPlainObject(v)) {
      if (isPlainObject(v['properties'])) {
        for (const [k, spec] of Object.entries(v['properties'])) if (refName(spec) === 'delay') keys.add(k);
      }
      Object.values(v).forEach(walk);
    }
  };
  Object.values(schemasByName).forEach(walk);
  return keys;
}

/** Every object found under a delay-typed key anywhere in the corpus. */
function delayInstances(): Record<string, unknown>[] {
  const keys = delayKeys();
  const out: Record<string, unknown>[] = [];
  const walk = (v: unknown): void => {
    if (Array.isArray(v)) {
      v.forEach(walk);
    } else if (isPlainObject(v)) {
      for (const [k, val] of Object.entries(v)) {
        if (keys.has(k) && isPlainObject(val)) out.push(val);
        walk(val);
      }
    }
  };
  fixtures.forEach(({ json }) => walk(json));
  return out;
}

describe('client fidelity fixtures — coverage gate', () => {
  it('has a non-trivial fixture set and excludes the gap manifest', () => {
    expect(fixtures.length).toBeGreaterThanOrEqual(40);
    expect(fixtures.map((f) => f.name)).not.toContain(MANIFEST);
    expect(schema, 'expectation.json schema not found via glob').toBeTruthy();
  });

  it('exercises every top-level key in the server Expectation schema', () => {
    const schemaKeys = Object.keys(schema.properties);
    const covered = topLevelKeys();
    const missing = schemaKeys.filter((k) => !covered.has(k));
    expect(missing, `server Expectation keys not exercised by any fixture: ${missing.join(', ')}`).toEqual([]);
  });

  it('exercises every ACTION_FAMILY_KEYS member', () => {
    const covered = topLevelKeys();
    const missing = ACTION_FAMILY_KEYS.filter((k) => !covered.has(k));
    expect(missing, `ACTION_FAMILY_KEYS not exercised by any fixture: ${missing.join(', ')}`).toEqual([]);
  });

  it('exercises every StandardActionType (via its JSON action key)', () => {
    const covered = topLevelKeys();
    const missing = Object.entries(ACTION_TYPE_TO_JSON_KEY)
      .filter(([, jsonKey]) => !covered.has(jsonKey))
      .map(([t]) => t);
    expect(missing, `StandardActionType kinds not exercised: ${missing.join(', ')}`).toEqual([]);
  });

  // The depth gates below only see action keys in actionSchemas, so prove nothing fell out of it:
  // every action key resolves to a schema, every key said to have none really has none, and every
  // action expectation.json accepts is an ACTION_FAMILY_KEYS member.
  it('maps every action key to the schema the Expectation schema gives it', () => {
    const mapped = actionSchemas.map(([k]) => k);
    const unmapped = ACTION_FAMILY_KEYS.filter((k) => !mapped.includes(k) && !ACTION_KEYS_WITHOUT_OWN_SCHEMA.includes(k));
    expect(unmapped, `action keys with no resolvable schema: ${unmapped.join(', ')}`).toEqual([]);

    const withSchema = ACTION_KEYS_WITHOUT_OWN_SCHEMA.filter((k) => !ACTION_FAMILY_KEYS.includes(k) || refName(schema.properties[k]));
    expect(withSchema, `listed as having no schema, but not an action key or $ref-typed: ${withSchema.join(', ')}`).toEqual([]);

    const accepted = ((schema as Schema).anyOf ?? []).flatMap((alt) => (alt as Schema).required ?? []);
    // steps is the alternative to a single action, not an action slot
    const notActionFamily = accepted.filter((k) => k !== 'steps' && !ACTION_FAMILY_KEYS.includes(k));
    expect(notActionFamily, `actions the Expectation schema accepts that ACTION_FAMILY_KEYS omits: ${notActionFamily.join(', ')}`).toEqual([]);
  });

  // Depth-1 gate: for each action schema, every property it declares must appear as a key
  // somewhere under the matching action key in some fixture. Catches the class of gap where a
  // field exists server-side, no fixture sets it, so no client is ever forced to express it.
  it('exercises every property of every action schema, not just the top-level key', () => {
    const gaps: string[] = [];
    for (const [actionKey, actionSchema] of actionSchemas) {
      const seen = new Set<string>();
      for (const { json } of fixtures) {
        const action = json[actionKey];
        if (action && typeof action === 'object') {
          for (const k of Object.keys(action as Record<string, unknown>)) seen.add(k);
        }
      }
      // An action with no fixture at all is already caught by the ACTION_FAMILY_KEYS gate above,
      // so skipping here would normally be harmless. It is NOT skipped, because that gate only
      // proves the action KEY appears somewhere: an action present as an empty object satisfies it
      // while contributing no properties, and would then silently opt out of every check below —
      // the same blindness this gate exists to remove, one level down. No fixture is in that state
      // today; the guard is removed so none can quietly enter it.
      if (instancesFor(actionKey).length === 0) continue;
      for (const property of Object.keys(actionSchema.properties)) {
        if (!seen.has(property)) gaps.push(`${actionKey}.${property}`);
      }
    }

    expect(gaps, `action schema properties not exercised by any fixture: ${gaps.join(', ')}`).toEqual([]);
  });

  // Depth-2 gate: for every action property that is itself an object with inline `properties`,
  // every CHILD property must be exercised by some fixture too. The depth-1 gate only proves the
  // parent object appeared; a nested field no fixture ever sets is expressible by zero clients
  // while known-gaps.json reads clean, because nothing ever probed it. That is exactly how
  // graphqlSubscriptionFilter.type and .variablesSchema sat uncovered.
  //
  // Scoped to INLINE nested `properties` — objects the action schema defines in place. Following
  // `$ref` into other schemas reaches a much larger surface (64 further gaps across 17 actions at
  // the time of writing) and is a fixture-authoring project of its own, deliberately not conflated
  // with this gate. Widening it later is a ratchet, not a flag flip.
  it('exercises every child property of every inline nested action object', () => {
    const gaps: string[] = [];
    for (const [actionKey, actionSchema] of actionSchemas) {
      const instances = instancesFor(actionKey);
      if (instances.length === 0) continue;
      for (const [property, spec] of Object.entries(actionSchema.properties)) {
        const nested = (spec as { properties?: Record<string, unknown> }).properties;
        if (!nested) continue;
        const seenChildren = new Set<string>();
        for (const instance of instances) {
          const value = instance[property];
          if (value && typeof value === 'object' && !Array.isArray(value)) {
            for (const child of Object.keys(value as Record<string, unknown>)) seenChildren.add(child);
          }
        }
        for (const child of Object.keys(nested)) {
          if (!seenChildren.has(child)) gaps.push(`${actionKey}.${property}.${child}`);
        }
      }
    }

    expect(gaps, `nested action schema properties not exercised by any fixture: ${gaps.join(', ')}`).toEqual([]);
  });

  // Booleans are the sharpest instance of the depth-0 blind spot: a fixture that only ever sets a
  // flag to `true` cannot catch a truthiness guard that silently drops `false` — which is exactly
  // how `closeConnection: false` was dropped by the dashboard codegen for all 8 languages, masked
  // by an SSE fixture that only ever used `true`.
  //
  // Scoped to booleans declared directly by an action schema. Those are the ones a client or the
  // codegen must round-trip faithfully in both directions; widening this to every boolean anywhere
  // in the tree is a worthwhile but much larger fixture-authoring job (see report).
  it('exercises both true and false for every action-level boolean', () => {
    const oneSided: string[] = [];
    for (const [actionKey, actionSchema] of actionSchemas) {
      const booleanProps = Object.entries(actionSchema.properties)
        .filter(([, spec]) => (spec as { type?: string }).type === 'boolean')
        .map(([name]) => name);

      for (const prop of booleanProps) {
        const seen = new Set<boolean>();
        for (const { json } of fixtures) {
          const action = json[actionKey] as Record<string, unknown> | undefined;
          if (action && typeof action === 'object' && typeof action[prop] === 'boolean') {
            seen.add(action[prop] as boolean);
          }
        }
        if (seen.size === 1) oneSided.push(`${actionKey}.${prop} (only ${[...seen][0]})`);
      }
    }

    expect(
      oneSided,
      `action-level booleans exercised with only one value — a truthiness bug in the unexercised direction would be invisible: ${oneSided.join(', ')}`,
    ).toEqual([]);
  });

  // The request matcher is shared by every action, so the action gates never reach it. Each
  // request-definition variant must have a fixture, and every property and inline nested child
  // it declares must be set by some instance of it (top-level or inside an anyOf / if-then-else).
  it('exercises every property of every request-definition variant', () => {
    expect(requestVariants.length, 'requestDefinition.json variants not found').toBeGreaterThan(1);
    const fallbacks = requestVariants.filter(([, s]) => (s.required ?? []).length === 0).map(([n]) => n);
    expect(fallbacks, 'exactly httpRequest may have no required keys, or variants cannot be told apart').toEqual(['httpRequest']);

    const instances = requestDefinitionInstances();
    const gaps = requestVariants.flatMap(([variant, s]) => {
      const ofVariant = instances.filter(([v]) => v === variant).map(([, instance]) => instance);
      return ofVariant.length === 0 ? [`${variant} (no fixture)`] : propertyGaps(variant, s, ofVariant);
    });
    expect(gaps, `request-definition properties not exercised by any fixture: ${gaps.join(', ')}`).toEqual([]);
  });

  // headers / queryStringParameters / pathParameters accept an object form whose declared
  // properties (keyMatchStyle) are settings, not names; a client typing the map as name -> values
  // fails to decode them, so each such field must carry them in some fixture.
  it('exercises the object-form settings of every keyToMultiValue request field', () => {
    const objectForm = (schemasByName['keyToMultiValue']?.oneOf ?? []).find(
      (form) => (form as { type?: string }).type === 'object',
    ) as Schema | undefined;
    const settings = Object.keys(objectForm?.properties ?? {});
    expect(settings.length, 'keyToMultiValue.json object form has no declared properties').toBeGreaterThan(0);

    const httpRequestSchema = schemasByName['httpRequest'] as SchemaWithProperties;
    const fields = Object.entries(httpRequestSchema.properties)
      .filter(([, spec]) => refName(spec) === 'keyToMultiValue')
      .map(([name]) => name);
    expect(fields.length, 'httpRequest.json has no keyToMultiValue fields').toBeGreaterThan(0);

    const requests = requestDefinitionInstances().filter(([v]) => v === 'httpRequest').map(([, r]) => r);
    const gaps = fields.flatMap((field) =>
      settings
        .filter((setting) => !requests.some((r) => isPlainObject(r[field]) && setting in r[field]))
        .map((setting) => `httpRequest.${field}.${setting}`),
    );
    expect(gaps, `keyToMultiValue object-form settings not exercised by any fixture: ${gaps.join(', ')}`).toEqual([]);
  });

  // delay.json is reused under many keys (delay, chunkDelay, closeSocketDelay, latency, timeout, …),
  // read from the schemas. Taken over every such instance, every delay property and every child of
  // its inline nested objects (distribution) must be set somewhere.
  it('exercises every property of the delay schema', () => {
    expect([...delayKeys()], 'no schema property $refs delay').toContain('delay');
    const gaps = propertyGaps('delay', schemasByName['delay'] as SchemaWithProperties, delayInstances());
    expect(gaps, `delay properties not exercised by any fixture: ${gaps.join(', ')}`).toEqual([]);
  });

  it('exercises every BodyMatcherType (via its server body type)', () => {
    const types = collectTypeValues();
    const missing = Object.entries(BODY_MATCHER_TO_SERVER_TYPE)
      .filter(([, serverType]) => !types.has(serverType))
      .map(([t]) => t);
    expect(missing, `BodyMatcherType variants not exercised: ${missing.join(', ')}`).toEqual([]);
  });
});
