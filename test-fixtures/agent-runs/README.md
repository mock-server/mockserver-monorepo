# Agent-run check fixtures

Each file is one agent-run check sent to `PUT /mockserver/llm/<check>` and the answer MockServer gave, so every
client can test that it sends the check as given and decodes the answer, without a running server.

```json
{
  "description": "what the case is",
  "request": { "method": "PUT", "path": "/mockserver/llm/verifyAgentRun", "body": { "run": { } } },
  "response": { "status": 406, "json": { "result": "FAIL", "passed": false } }
}
```

- `request.body` is the JSON a client sends. A client that builds it from typed fields must produce the same JSON,
  with nothing added: MockServer applies the defaults.
- `response.status` is the verdict: `202` passed, `406` did not pass (a failed check, or an `INCONCLUSIVE` one
  where the evidence cannot decide), `400` the check is invalid, `200` for `explainAgentRun`.
- Every verdict has `result` (`PASS`, `FAIL` or `INCONCLUSIVE`), `passed`, `summary` and `text`, then the check's
  own fields. `text` is the verdict worded for a failure message; a client raising on a `406` uses it as the message
  and keeps the whole body on the error.
- `verifyAgentRun-newer-server.json` is synthetic, derived by `capture.py` from the wrong-order answer: a `result`, a
  problem `kind` and fields this server does not send. Clients must decode it, keep what they do not know, and still
  report it as not passed. Every other file is a real answer.

`requests/empty-and-zero-values.json` is not an answer: it lists checks whose optional fields are set to an empty or
zero value, which every client must send exactly as written, and unset checks, which send `{}`. `capture.py` does not
touch it.

The checks are described at https://www.mock-server.com/mock_server/ai_agent_evals.html.

## Refreshing

Refresh the fixtures whenever the checks' JSON changes. Build the server jar from the tree with the change (in a
scratch copy if another session owns that tree), start it on a free port with nothing else sent to it, run
`capture.py`, stop the server and review the diff:

```bash
cd mockserver
./mvnw -o -B package -pl mockserver-netty -am -DskipTests -DskipITs -Dcheckstyle.skip -Djacoco.skip -Dspotbugs.skip
java -jar mockserver-netty/target/mockserver-netty-*-jar-with-dependencies.jar -serverPort 1099 &
python3 ../test-fixtures/agent-runs/capture.py --url http://localhost:1099
kill %1
```

`capture.py` scripts three OpenAI agent runs (`paris-3` calls search then book, `paris-4` calls them the other way
round, `local-1` uses a model with no list price), sends every check, and rewrites every file. It needs an empty
server: a second run against the same server sees each run twice. Then rerun each client's fixture tests; a new
field in the JSON must not fail them.
