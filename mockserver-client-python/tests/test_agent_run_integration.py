"""The agent-run checks against a running MockServer: records one OpenAI agent
run under a run value of its own, then checks it. Never resets or clears the
server."""

from __future__ import annotations

import json
import urllib.request
import uuid

import pytest

from mockserver import MockServerClient, MockServerVerificationError

pytestmark = pytest.mark.integration

COMPLETIONS = "/v1/chat/completions"


def _completion(number: int, message: dict, prompt_tokens: int) -> dict:
    return {
        "id": f"chatcmpl-{number}", "object": "chat.completion", "created": number, "model": "gpt-4o",
        "choices": [{"index": 0, "message": message,
                     "finish_reason": "tool_calls" if message.get("tool_calls") else "stop"}],
        "usage": {"prompt_tokens": prompt_tokens, "completion_tokens": 50,
                  "total_tokens": prompt_tokens + 50},
    }


def _put(base: str, path: str, body) -> int:
    request = urllib.request.Request(base + path, data=json.dumps(body).encode("utf-8"), method="PUT")
    request.add_header("Content-Type", "application/json")
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.status


def _post(base: str, path: str, body, run_value: str) -> int:
    request = urllib.request.Request(base + path, data=json.dumps(body).encode("utf-8"), method="POST")
    request.add_header("Content-Type", "application/json")
    request.add_header("x-eval-run", run_value)
    with urllib.request.urlopen(request, timeout=30) as response:
        return response.status


@pytest.fixture(scope="module")
def recorded_run(mockserver_url):
    host, port = mockserver_url
    base = f"http://{host}:{port}"
    run_value = f"python-{uuid.uuid4()}"
    replies = [
        {"role": "assistant", "content": None, "tool_calls": [
            {"id": "call_1", "type": "function",
             "function": {"name": "search", "arguments": json.dumps({"city": "Paris"})}}]},
        {"role": "assistant", "content": json.dumps({"hotel": "Ritz"})},
    ]
    expectations = [
        {"priority": 100 - turn, "times": {"remainingTimes": 1},
         "httpRequest": {"method": "POST", "path": COMPLETIONS, "headers": {"x-eval-run": [run_value]}},
         "httpResponse": {"headers": {"content-type": ["application/json"]},
                          "body": json.dumps(_completion(turn + 1, reply, 1000 + 100 * turn))}}
        for turn, reply in enumerate(replies)
    ]
    assert _put(base, "/mockserver/expectation", expectations) == 201
    question = {"role": "user", "content": "Book a hotel in Paris"}
    assert _post(base, COMPLETIONS, {"model": "gpt-4o", "messages": [question]}, run_value) == 200
    history = [question, replies[0], {"role": "tool", "tool_call_id": "call_1", "content": "Ritz, 300 EUR"}]
    assert _post(base, COMPLETIONS, {"model": "gpt-4o", "messages": history}, run_value) == 200
    with MockServerClient(host, port) as client:
        yield client, {"source": "header", "name": "x-eval-run", "value": run_value}


def test_verify_agent_run_passes_when_the_run_called_search(recorded_run):
    client, run = recorded_run
    result = client.verify_agent_run({"run": run, "expectedTools": [{"name": "search"}]})
    assert (result.status, result.passed, result.body["result"]) == (202, True, "PASS")
    assert result.result == "PASS"
    assert result.text.startswith("PASS: ")


def test_check_agent_run_reports_a_missing_call(recorded_run):
    client, run = recorded_run
    result = client.check_agent_run({"run": run, "expectedTools": [{"name": "book"}]})
    assert (result.status, result.passed) == (406, False)
    assert any(problem["kind"] == "MISSING_CALL" for problem in result.body["problems"]), result.body


def test_verify_agent_run_raises_a_missing_call(recorded_run):
    client, run = recorded_run
    with pytest.raises(MockServerVerificationError) as raised:
        client.verify_agent_run({"run": run, "expectedTools": [{"name": "book"}]})
    assert raised.value.status == 406
    assert str(raised.value) == json.loads(raised.value.body)["text"]
    assert str(raised.value).startswith("FAIL: ")
    assert "MISSING_CALL" in raised.value.body


def test_the_older_checks_and_explain_answer(recorded_run):
    client, run = recorded_run
    tool_call = client.check_tool_call({"provider": "OPENAI", "toolName": "search", "run": run})
    assert (tool_call.passed, tool_call.result) == (True, "PASS")
    assert client.check_cost_budget({"provider": "OPENAI", "maxCostUsd": 0.05, "run": run}).passed
    structured = client.check_structured_output({"provider": "OPENAI", "schema": {"type": "object"}, "run": run})
    assert (structured.status, structured.passed) == (202, True), structured.body
    summary = client.explain_agent_run({"provider": "OPENAI", "run": run})
    assert summary["toolCallSequence"] == ["search"]
