#!/usr/bin/env python3
"""Evaluate a tool-using agent against a mock LLM and mock MCP servers.

MockServer plays the model (a scripted OpenAI chat completions API) and the
tools (MCP servers). Each run checks what the agent did, using MockServer's
own verification, and the script prints a pass rate. Exit status: 0 when the
pass rate meets --min-pass-rate, 1 when it does not, and 2 when the eval stops
without a pass rate: at the first exception the agent raises (a bug in the
agent, shown with its traceback), or when the model cannot be reached, answers
with an HTTP error, or a run had no checks.

    python eval_agent.py --reset-server                       # the agent as written
    python eval_agent.py --reset-server --agent no-timeout    # waits for a slow tool, retries errors
    python eval_agent.py --reset-server --agent drops-tool-result
    python eval_agent.py --reset-server --model-url URL       # a live model; only the tools are mocked
"""

import argparse
import json
import os
import sys
import traceback
import urllib.error
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

from mockserver import (
    Delay,
    Expectation,
    HttpRequest,
    JsonPathBody,
    JsonRpcBody,
    MockServerClient,
    MockServerVerificationError,
    Provider,
    VerificationTimes,
    completion,
    mcp_mock,
    tool_use,
    usage,
)
from mockserver.llm import ConversationPredicates, HttpLlmResponse
from mockserver.models import Body

from agent import Agent

HOST = os.environ.get("MOCKSERVER_HOST", "localhost")
PORT = int(os.environ.get("MOCKSERVER_PORT", "1080"))
BASE_URL = f"http://{HOST}:{PORT}"
RUN_HEADER = "x-eval-run"
TOOL_REPLY = "Sunny, 21C"
TOOL_ERROR = "upstream weather service unavailable"
SLOW_TOOL_SECONDS = 10  # far longer than the agent's 2 second tool timeout

# Each case gives the agent a different MCP server; the model is the same.
CASES = {
    "happy-path": "/mcp",
    "tool-timeout": "/mcp-slow",
    "tool-error": "/mcp-broken",
}

# What a correct agent sends the model as the tool result in each case.
EXPECTED_TOOL_RESULT = {
    "happy-path": TOOL_REPLY,
    "tool-timeout": "ERROR: tool get_weather timed out",
    "tool-error": f"ERROR: tool get_weather returned an error: {TOOL_ERROR}",
}


# --- the scripted model ------------------------------------------------------

def llm_turn(priority, reply, **predicates):
    """One scripted model reply, chosen by what the conversation contains."""
    return Expectation(
        priority=priority,
        http_request=HttpRequest(method="POST", path="/v1/chat/completions"),
        http_llm_response=HttpLlmResponse(
            provider=Provider.OPENAI,
            model="gpt-4o-mini",
            completion=reply,
            conversation_predicates=ConversationPredicates(**predicates) if predicates else None,
        ),
    )


def mock_model(client):
    client.upsert(
        # The tool failed: the model apologises.
        llm_turn(20, completion(text="Sorry, I could not get the weather right now.",
                                usage=usage(input_tokens=60, output_tokens=12)),
                 contains_tool_result_for="get_weather", latest_message_contains="ERROR"),
        # The tool's real result arrived: the model uses it.
        llm_turn(10, completion(text="It is sunny and 21C in Paris.",
                                usage=usage(input_tokens=60, output_tokens=10)),
                 contains_tool_result_for="get_weather", latest_message_contains=TOOL_REPLY),
        # Anything else: the model asks for the weather tool.
        llm_turn(0, completion(tool_calls=[tool_use("get_weather", '{"city": "Paris"}', "call_1")],
                               stop_reason="tool_calls",
                               usage=usage(input_tokens=40, output_tokens=8))),
    )


# --- the mock tools ----------------------------------------------------------

def weather_server(path, reply, is_error=False):
    return (mcp_mock(path)
            .with_server_name("WeatherServer")
            .with_tool("get_weather")
            .with_description("Get the current weather for a city")
            .with_input_schema('{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}')
            .responding_with(reply, is_error=is_error)
            .and_()
            .build())


def mock_tools(client):
    client.upsert(*weather_server("/mcp", TOOL_REPLY))
    client.upsert(*weather_server("/mcp-broken", TOOL_ERROR, is_error=True))
    slow = weather_server("/mcp-slow", TOOL_REPLY)
    for expectation in slow:
        if isinstance(expectation.http_request.body, JsonPathBody):  # the tools/call reply
            expectation.http_response_template.delay = Delay(time_unit="SECONDS", value=SLOW_TOOL_SECONDS)
    client.upsert(*slow)


# --- the agents to evaluate ----------------------------------------------------

class DropsToolResults(Agent):
    """A broken agent: it calls the tool, then sends the model an empty result."""

    def _call_tool(self, name, arguments):
        super()._call_tool(name, arguments)
        return ""


def make_agent(kind, model_url, mcp_url, run_id, llm_headers):
    headers = {RUN_HEADER: run_id}
    if kind == "no-timeout":  # a broken agent: waits for ever on a tool, retries failures twice
        return Agent(model_url, mcp_url, headers, llm_headers, tool_timeout=None, tool_retries=2)
    if kind == "drops-tool-result":
        return DropsToolResults(model_url, mcp_url, headers, llm_headers)
    return Agent(model_url, mcp_url, headers, llm_headers)


# --- MockServer's own MCP tools, called over plain HTTP ------------------------

class MockServerMcp:
    """A minimal client for MockServer's MCP endpoint, /mockserver/mcp."""

    def __init__(self, base_url):
        self.url = f"{base_url}/mockserver/mcp"
        self.session = None
        self._post({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {
            "protocolVersion": "2025-03-26", "capabilities": {},
            "clientInfo": {"name": "agent-eval", "version": "1.0"}}})
        self._post({"jsonrpc": "2.0", "method": "notifications/initialized"})

    def call(self, tool, arguments):
        reply = self._post({"jsonrpc": "2.0", "id": 2, "method": "tools/call",
                            "params": {"name": tool, "arguments": arguments}})
        return json.loads(reply["result"]["content"][0]["text"])

    def _post(self, body):
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
        if self.session:
            headers["Mcp-Session-Id"] = self.session
        request = urllib.request.Request(self.url, data=json.dumps(body).encode(), headers=headers, method="POST")
        with urllib.request.urlopen(request, timeout=10) as response:
            self.session = self.session or response.headers.get("Mcp-Session-Id")
            text = response.read()
            return json.loads(text) if text else {}


# --- one run, and the checks on it -------------------------------------------

class CouldNotRun(Exception):
    """The eval cannot score this run, so it reports no pass rate rather than a misleading one."""

    def __init__(self, message, details=""):
        super().__init__(message)
        self.details = details


def mcp_call(path, run_id, body):
    return HttpRequest(method="POST", path=path, headers={RUN_HEADER: run_id}, body=body)


def check(results, name, fn):
    try:
        fn()
        results.append((name, True, ""))
    except (MockServerVerificationError, AssertionError) as e:
        results.append((name, False, str(e).split(", expected:")[0].splitlines()[0][:100]))


def agent_bug(agent_kind, case):
    return CouldNotRun(f"the {agent_kind} agent raised an exception in the {case} case. That is a bug in "
                       "the agent, so the eval stops and shows it to you instead of scoring it",
                       traceback.format_exc())


def run_once(client, mcp, case, agent_kind, model_url, llm_headers):
    run_id = uuid.uuid4().hex[:8]
    path = CASES[case]
    scripted = model_url is None
    agent = make_agent(agent_kind, model_url or f"{BASE_URL}/v1/chat/completions",
                       f"{BASE_URL}{path}", run_id, llm_headers)
    try:
        answer = agent.ask("What is the weather in Paris?")
    except urllib.error.HTTPError as e:
        if not scripted and e.filename == model_url:
            raise CouldNotRun(f"the model at {model_url} returned HTTP {e.code}; "
                              "that is a problem with the model or its key, not the agent") from None
        raise agent_bug(agent_kind, case) from None
    except (urllib.error.URLError, TimeoutError) as e:  # MockServer has just answered, so it is the model
        where = f"the model at {model_url}" if model_url else "MockServer"
        raise CouldNotRun(f"{where} could not be reached or did not answer in time ({e})") from None
    except Exception:
        raise agent_bug(agent_kind, case) from None
    results = []

    def gave_the_scripted_answer():
        expected = "it is sunny and 21c" if case == "happy-path" else "sorry, i could not get the weather"
        assert expected in answer.lower(), f"answer was {answer!r}"

    def called_tools_in_order():
        client.verify_sequence(
            mcp_call(path, run_id, JsonRpcBody(method="initialize")),
            mcp_call(path, run_id, JsonRpcBody(method="tools/list")),
            mcp_call(path, run_id, JsonPathBody(
                "$[?(@.method == 'tools/call' && @.params.name == 'get_weather'"
                " && @.params.arguments.city == 'Paris')]")),
        )

    def called_the_tool_once():
        client.verify(mcp_call(path, run_id, JsonPathBody("$[?(@.method == 'tools/call')]")),
                      VerificationTimes.exactly(1))

    def sent_the_model_the_tool_result():
        client.verify(
            HttpRequest(method="POST", path="/v1/chat/completions", headers={RUN_HEADER: run_id},
                        body=Body(type="STRING", string=EXPECTED_TOOL_RESULT[case], sub_string=True)),
            VerificationTimes.exactly(1))

    def model_asked_for_the_tool_once():
        run = mcp.call("explain_agent_run", {"provider": "OPENAI", "isolationType": "header",
                                             "isolationKey": RUN_HEADER, "isolationValue": run_id})
        assert run["toolCallSequence"] == ["get_weather"], f"model asked for {run['toolCallSequence']}"

    check(results, "called initialize, tools/list, then get_weather(city=Paris)", called_tools_in_order)
    check(results, "called the tool exactly once", called_the_tool_once)
    if scripted:  # these need the scripted model, or the model traffic passing through MockServer
        check(results, "gave the scripted answer", gave_the_scripted_answer)
        check(results, "sent the model the tool's result", sent_the_model_the_tool_result)
        check(results, "model asked for get_weather once", model_asked_for_the_tool_once)
    if not results:
        raise CouldNotRun(f"no checks ran in the {case} case")
    return case, results


# --- many runs, one pass rate -------------------------------------------------

def parse_args():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--runs", type=int, default=5, help="runs per case, at least 1")
    parser.add_argument("--min-pass-rate", type=float, default=1.0,
                        help="the fraction of runs that must pass, from 0 to 1, e.g. 0.9")
    parser.add_argument("--agent", choices=["good", "no-timeout", "drops-tool-result"], default="good")
    parser.add_argument("--model-url", help="a live OpenAI-compatible chat completions URL; "
                                            "the key is read from OPENAI_API_KEY")
    parser.add_argument("--reset-server", action="store_true",
                        help="allow the eval to delete every expectation and log on the MockServer")
    args = parser.parse_args()
    if args.runs < 1:
        parser.error("--runs must be at least 1")
    if not 0 <= args.min_pass_rate <= 1:
        parser.error("--min-pass-rate is a fraction from 0 to 1, e.g. 0.9 for 90%")
    if args.model_url and not os.environ.get("OPENAI_API_KEY"):
        parser.error("--model-url needs the model's API key in OPENAI_API_KEY "
                     "(for a model that needs no key, set it to any value)")
    if not args.reset_server:
        parser.error(f"the eval resets the MockServer at {BASE_URL}, deleting every expectation and "
                     "recorded request on it; use a MockServer of your own and pass --reset-server")
    return args


def main():
    args = parse_args()
    llm_headers = {"Authorization": f"Bearer {os.environ['OPENAI_API_KEY']}"} if args.model_url else {}
    print(f"agent: {args.agent}, model: {args.model_url or 'scripted'}, {args.runs} runs per case")

    with MockServerClient(HOST, PORT) as client:
        client.reset()
        if args.model_url is None:
            mock_model(client)
        mock_tools(client)
        mcp = MockServerMcp(BASE_URL)

        def run(case, agent_kind="good"):
            return run_once(client, mcp, case, agent_kind, args.model_url, llm_headers)

        with ThreadPoolExecutor(max_workers=8) as pool:  # runs share one MockServer
            if args.model_url is None:
                list(pool.map(run, CASES))  # warm-up: one run per case, not counted
            jobs = [case for case in CASES for _ in range(args.runs)]
            outcomes = list(pool.map(lambda case: run(case, args.agent), jobs))

    passed_runs = 0
    for case in CASES:
        runs = [results for c, results in outcomes if c == case]
        passed = sum(all(ok for _, ok, _ in results) for results in runs)
        passed_runs += passed
        print(f"{case:<13} {passed}/{len(runs)} runs passed")
        failures = {}
        for results in runs:
            for name, ok, detail in results:
                if not ok:
                    failures.setdefault(name, detail)  # the first failure of each check
        for name, detail in failures.items():
            print(f"    FAIL {name}: {detail}")

    rate = passed_runs / len(outcomes)
    print(f"pass rate: {passed_runs}/{len(outcomes)} ({rate:.0%}), required {args.min_pass_rate:.0%}")
    sys.exit(0 if rate >= args.min_pass_rate else 1)


if __name__ == "__main__":
    try:
        main()
    except CouldNotRun as e:
        print(f"{e.details}stopped: {e}. No pass rate is reported.", file=sys.stderr)
        sys.exit(2)
    except Exception:
        traceback.print_exc()
        sys.exit(2)
