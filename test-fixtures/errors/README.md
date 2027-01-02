# Error fixtures

Each file is one bad control-plane request and the error MockServer answers it with, so every client and UI can test
its error handling against the same cases without a running server.

```json
{
  "description": "what the case is",
  "request": { "method": "PUT", "path": "/mockserver/expectation", "body": "..." },
  "response": {
    "status": 400,
    "contentTypeWithoutAccept": "text/plain; charset=utf-8",
    "text": "the body for Accept: text/plain",
    "json": { "the body for": "Accept: application/json" }
  }
}
```

- `request.body` is the exact body sent, as a string, so a malformed body stays malformed.
- `operation`, when present, names the operation the case is for, as `METHOD /path` in the REST API specification.
  A case has it when its path fills in a template (`/mockserver/loadScenario/nope` is
  `GET /mockserver/loadScenario/{name}`), or when it sends a method the path does not have, which is how an
  operation that reads no input is covered (its `405`). Without it the operation is the request's method and path,
  less any query string. An empty `operation` marks a case that is for no operation, such as a path no endpoint has.
  The request path must be the operation's path, with any template filled in.
- `configuration`, when present, is a set of settings applied with `PUT /mockserver/configuration` for that case only,
  such as `{"wasmEnabled": true}` for a case that needs a feature turned on.
- With no `Accept` header the server answers in `contentTypeWithoutAccept`, with the `text` or `json` body to match.
- `legacyJsonFields`, when present, lists the top-level fields MockServer 9.4.1 sent in its JSON error for the same <!-- version-ref:keep -->
  request. The JSON answer must still have each of them, so a JSON error only ever gains fields.
- A `timestamp` in `json` is written as `<timestamp>`, and a `correlationId` the server made up, rather than one the
  request named, as `<correlationId>`, as their values differ on every run.
- The error format and each `kind` are described at https://www.mock-server.com/mock_server/errors.html. Match on
  `kind`, `status` and a problem's `location`, not on the wording, which may improve.

`ErrorContractTest` in `mockserver-netty` sends every case to a running server and fails if an answer differs from its
file. After an intended change, rewrite the files and review the diff:

```bash
cd mockserver && ./mvnw -pl mockserver-netty -am test -Dtest=ErrorContractTest \
  -Dsurefire.failIfNoSpecifiedTests=false -Dmockserver.updateErrorFixtures=true
```

A control-plane operation with no case here is listed in
`mockserver/mockserver-netty/src/test/resources/org/mockserver/netty/errors/pending-operations.txt`; add a case and
delete its line when its errors move to this format.
