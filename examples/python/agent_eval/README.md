# Agent Eval Example

## What it demonstrates

A repeatable, offline test of an AI agent's behaviour, with no API key. MockServer
plays both the model and the tools:

- **The agent under test** ([`agent.py`](agent.py)) is a small tool-using agent written
  with the Python standard library. It talks to an OpenAI-style chat completions API and
  calls tools on an MCP server.
- **The scripted model** is three `httpLlmResponse` expectations. Each reply is chosen by
  what the conversation holds (`conversationPredicates`): use the tool's result once it
  arrives, apologise when the result is an error, and otherwise ask for the `get_weather` tool.
- **The mock tools** are three MCP servers built with `mcp_mock(...)`: one healthy, one
  that takes 10 seconds to answer (the agent gives up on a tool after 2 seconds), and one
  that returns `isError: true`.
- **The checks** use MockServer's own verification, scoped to one run by an `x-eval-run`
  header: the agent called `initialize`, `tools/list`, then `get_weather` with
  `city=Paris`, in that order (`verify_sequence`); it called the tool exactly once
  (`verify`); it sent the model the tool's result, or the right error; the answer is the
  scripted one; and the model asked for `get_weather` once (MockServer's
  `explain_agent_run` MCP tool).
- **The pass rate**: every case runs several times in parallel against one MockServer,
  after one uncounted warm-up run per case. The script exits 0 when the pass rate meets
  `--min-pass-rate`, 1 when it does not, and 2 when the eval stops without a pass rate. It
  stops at the first exception the agent raises, whatever `--min-pass-rate` is: that is a
  bug in the agent, so the eval shows it to you, with its traceback, rather than scoring it.
  It also stops if the model cannot be reached or answers with an HTTP error, or if a run
  had no checks.
- **Two broken agents** show the checks catching real bugs: `--agent no-timeout` waits
  for ever on a slow tool and retries failed tools, and `--agent drops-tool-result` sends
  the model an empty tool result.

With a scripted model, this tests the agent's code, tool use and error handling, not the
model's quality. To test a real model, keep the model live and mock only the tools; see
[Evaluating AI Agents](https://www.mock-server.com/mock_server/ai_agent_evals.html).

## Prerequisites

- Docker
- `curl`
- Python 3.9+ (`run.sh` creates a `.venv` here and installs the client from
  [`requirements.txt`](requirements.txt), pinned by version and hash; if that install was
  interrupted, `rm -rf .venv` and run again)

## Run

```bash
git clone https://github.com/mock-server/mockserver-monorepo.git
cd mockserver-monorepo/examples/python/agent_eval
./run.sh                              # 5 runs of each case
./run.sh --runs 20                    # more runs
./run.sh --agent no-timeout           # a broken agent: waits for a slow tool, retries errors
./run.sh --agent drops-tool-result    # a broken agent: sends the model an empty tool result
```

`run.sh` starts the MockServer image that matches the client version in
`requirements.txt` on a free local port, and removes it when it finishes.

To use a MockServer that is already running, set `MOCKSERVER_PORT` (and `MOCKSERVER_HOST`
if it is not on localhost). The eval
starts by resetting the server, which deletes every expectation and recorded request on
it, so it refuses unless you also pass `--reset-server`. Use a MockServer of your own,
never a shared one.

To evaluate a real model, point the agent at it and keep the mock tools. The key is read
from `OPENAI_API_KEY` and sent to the model only:

```bash
OPENAI_API_KEY=... ./run.sh --model-url https://api.openai.com/v1/chat/completions --runs 20 --min-pass-rate 0.9
```

In that mode the eval does not script the model, does no warm-up runs, and skips the three
checks that need the scripted model: the answer, the tool result sent to the model, and
`explain_agent_run`. It refuses to start without `OPENAI_API_KEY`. If the model cannot be
reached or answers with an HTTP error, such as 401 for a bad key or 429 for a rate limit,
the eval stops with exit 2 instead of counting it against the agent. An exception from the
agent, for example on a malformed tool call from the model, also stops the eval.
`--min-pass-rate` is a fraction from 0 to 1.

[`check_example.py`](check_example.py) is how CI tests this example. With `--reset-server`
it resets two MockServers, then checks that every agent prints exactly the expected output
below, and that live-model mode gives the expected result against the second MockServer,
standing in for the model, which must be the only one to receive the API key. With
`--snippets` it checks that the website page's snippets match
this example.

## Expected output

```
waiting for MockServer on port 58202
agent: good, model: scripted, 5 runs per case
happy-path    5/5 runs passed
tool-timeout  5/5 runs passed
tool-error    5/5 runs passed
pass rate: 15/15 (100%), required 100%
```

With `--agent no-timeout` the script exits 1:

```
waiting for MockServer on port 58579
agent: no-timeout, model: scripted, 5 runs per case
happy-path    5/5 runs passed
tool-timeout  0/5 runs passed
    FAIL gave the scripted answer: answer was 'It is sunny and 21C in Paris.'
    FAIL sent the model the tool's result: Request not found exactly once
tool-error    0/5 runs passed
    FAIL called the tool exactly once: Request found 3 times but should have been found exactly once
pass rate: 5/15 (33%), required 100%
```

With `--agent drops-tool-result` every run fails (exit 1): without the tool's result, the
scripted model keeps asking for the tool until the agent runs out of steps:

```
agent: drops-tool-result, model: scripted, 5 runs per case
happy-path    0/5 runs passed
    FAIL called the tool exactly once: Request found 5 times but should have been found exactly once
    FAIL gave the scripted answer: answer was 'I could not finish within the step limit.'
    FAIL sent the model the tool's result: Request not found exactly once
    FAIL model asked for get_weather once: model asked for ['get_weather', 'get_weather', 'get_weather', 'get_weather']
tool-timeout  0/5 runs passed
    FAIL called the tool exactly once: Request found 5 times but should have been found exactly once
    FAIL gave the scripted answer: answer was 'I could not finish within the step limit.'
    FAIL sent the model the tool's result: Request not found exactly once
    FAIL model asked for get_weather once: model asked for ['get_weather', 'get_weather', 'get_weather', 'get_weather']
tool-error    0/5 runs passed
    FAIL called the tool exactly once: Request found 5 times but should have been found exactly once
    FAIL gave the scripted answer: answer was 'I could not finish within the step limit.'
    FAIL sent the model the tool's result: Request not found exactly once
    FAIL model asked for get_weather once: model asked for ['get_weather', 'get_weather', 'get_weather', 'get_weather']
pass rate: 0/15 (0%), required 100%
```

The output says the tool was called 5 times but lists 4 tool requests from the model.
That is not a contradiction: `explain_agent_run` reads the requests the agent sent the model, and the
model's 5th tool request is in its last reply, which no later request carries.

The port number changes on each run.
