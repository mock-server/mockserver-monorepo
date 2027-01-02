# Unknown-field fixtures

**Outcome:** each file is one expectation that carries fields no client model knows. A client that reads it into its
typed model and writes the model back must send every unknown field unchanged, at every level, so MockServer can
name it and suggest the right one (`did you mean "httpRequest"?`). None of these files is a valid expectation:
MockServer refuses each one, which is the point.

| File | What it carries |
|---|---|
| `top_level_typo.json` | A mistyped top-level key (`httpRequst`), the case a user hits first |
| `nested_objects.json` | Unknown keys on the expectation, the request and its body, the response, its delay and connection options, `times` and `timeToLive`; unknown values that are objects, arrays, `null` and booleans |
| `arrays.json` | Unknown keys inside array elements: `httpResponses`, `beforeActions` (and the request and timeout inside one), `afterActions` |
| `numbers.json` | Unknown numbers past what a double holds exactly: 2^53 + 1, the largest 64-bit unsigned and smallest signed integer, a 30-digit integer, a 34-digit decimal and `1.5e300` |
| `field_order.json` | Unknown keys written out of alphabetical order, between known ones |
| `expected-problems.json` | For each file above, the problem pointers MockServer answers with |

## What a client test checks

1. Read the file into the client's typed `Expectation`, write it back, and compare with the file: equal as JSON, with
   no key lost, added or sent twice.
2. The unknown keys of one object keep the order they were written in. Known fields are written in the model's own
   order, before the unknown ones, as before.
3. Every number keeps its exact text, where the language's JSON library can hold it.
4. Live, against a MockServer built from this tree: sending `top_level_typo.json` is refused with `400`, kind
   `INVALID_EXPECTATION`, and a problem whose `hint` suggests `httpRequest`. Sending any file is refused with a
   problem at each `pointer` listed for it in `expected-problems.json`, which is what MockServer reports when it is
   sent the file as written. (MockServer does not report `bodyExtra`, since a body may carry other fields, but a client
   must still keep it.)

A client that sends expectations as an array, as most `upsert` calls do, gets each pointer with `/0` in front (for
example `/0/httpRequst`).

`expected-problems.json` is not an expectation, so a client reads only the other `*.json` files as expectations.

A client records here what its JSON library cannot keep:

- **Go:** a JSON value the model holds as `interface{}`, such as a JSON `body`, is read into a generic map, as it
  always was. Unknown keys inside it are sent sorted, with their numbers as `float64`. Everywhere else, unknown
  members keep their exact text and the order they were written in.
- **.NET (System.Text.Json):** a key whose name is the JSON name of a property the client never sends
  (`headerMatchers`, `queryStringParameterMatchers`, `cookieMatchers`, `pathParameterMatchers` and the
  `*KeyMatchStyle` names) is dropped. Matcher objects in headers, query parameters and cookies are read only when the
  serializer options include the client's `HttpRequestConverter`; without it `JsonSerializer` throws. With a user's
  own source-generated `JsonSerializerContext` nothing extra is kept, with no warning. Numbers keep their exact text
  and unknown keys keep their order.
- **Rust (`serde_json` without `arbitrary_precision` and `preserve_order`):** an unknown integer beyond the 64-bit
  range (`beyondU64`) and the 34-digit decimal (`longDecimal`) are read as a double and sent as that double
  (`1.2345678901234568e+29`, `0.1`). Integers that fit 64 bits keep their text. A double such as `1.5e300` keeps its
  value but is written `1.5e+300`. Unknown keys of one object, and the keys inside an unknown value, are sent sorted
  after the known fields, not as written (and `upsert` sorts every key, as it did before). Turning on either feature
  would change the bytes every existing model sends, so the client does not.
  Inside a matcher object that carries other fields, `not: false`, `optional: false` and an empty `value` are left
  out, as MockServer writes them.
