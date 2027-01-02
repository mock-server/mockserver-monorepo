"""Every case in test-fixtures/agent-runs, answered by a local server standing
in for MockServer: the client sends the check as given, check_* returns a 202
and a 406 alike, verify_* raises a 406 as a failed verification in the server's
words, and any other answer raises the server's error."""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

from mockserver import (
    AgentCheckResult,
    AsyncMockServerClient,
    MockServerClient,
    MockServerServerError,
    MockServerVerificationError,
)

FIXTURES = Path(__file__).resolve().parents[2] / "test-fixtures" / "agent-runs"
CASES = {p.stem: json.loads(p.read_text(encoding="utf-8")) for p in sorted(FIXTURES.glob("*.json"))}
CHECKS = {
    "verifyAgentRun": ("verify_agent_run", "check_agent_run"),
    "verifyToolCall": ("verify_tool_call", "check_tool_call"),
    "verifyCostBudget": ("verify_cost_budget", "check_cost_budget"),
    "verifyStructuredOutput": ("verify_structured_output", "check_structured_output"),
}
VERIFY_CASES = [name for name, case in CASES.items() if case["request"]["path"] != "/mockserver/llm/explainAgentRun"]
EMPTY_AND_ZERO = json.loads((FIXTURES / "requests" / "empty-and-zero-values.json").read_text(encoding="utf-8"))["cases"]


class _Handler(BaseHTTPRequestHandler):
    answer: tuple[int, str] = (200, "")
    requests: list[dict] = []

    def do_PUT(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length).decode("utf-8") if length else ""
        _Handler.requests.append(
            {"method": "PUT", "path": self.path, "body": body, "accept": self.headers.get("Accept")}
        )
        status, text = _Handler.answer
        data = text.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, format, *args):
        pass


@pytest.fixture(scope="module")
def port():
    server = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    yield server.server_address[1]
    server.shutdown()
    server.server_close()


def _endpoint(case: dict) -> str:
    return case["request"]["path"][len("/mockserver/llm/"):]


def _answer(case: dict) -> str:
    _Handler.requests = []
    raw = json.dumps(case["response"]["json"])
    _Handler.answer = (case["response"]["status"], raw)
    return raw


def _assert_sent(case: dict) -> None:
    assert len(_Handler.requests) == 1
    sent = _Handler.requests[0]
    assert sent["method"] == case["request"]["method"]
    assert sent["path"] == case["request"]["path"]
    assert sent["accept"] == "application/json"
    assert json.loads(sent["body"]) == case["request"]["body"]


def _verdict_text(json_body: dict, raw: str) -> str:
    return json_body["text"] if isinstance(json_body.get("text"), str) else raw


def _server_text(json_body: dict, raw: str) -> str:
    for field in ("text", "message", "error"):
        if isinstance(json_body.get(field), str):
            return json_body[field]
    return raw


def test_reads_every_fixture():
    assert len(CASES) >= 14


@pytest.mark.parametrize("name", VERIFY_CASES)
def test_check_returns_a_pass_and_a_fail_and_raises_anything_else(port, name):
    case = CASES[name]
    status = case["response"]["status"]
    body = case["response"]["json"]
    raw = _answer(case)
    check = getattr(MockServerClient("127.0.0.1", port), CHECKS[_endpoint(case)][1])
    if status in (202, 406):
        result = check(case["request"]["body"])
        assert isinstance(result, AgentCheckResult)
        assert result.status == status
        assert result.passed is (status == 202)
        assert result.body == body
        assert result.result == body["result"]
        assert result.summary == body["summary"]
        assert result.text == body["text"]
        assert result.problems == body["problems"]
    else:
        with pytest.raises(MockServerServerError) as raised:
            check(case["request"]["body"])
        assert not isinstance(raised.value, MockServerVerificationError)
        assert raised.value.status == status
        assert str(raised.value) == _server_text(body, raw)
    _assert_sent(case)


@pytest.mark.parametrize("name", VERIFY_CASES)
def test_verify_returns_a_pass_and_raises_anything_else(port, name):
    case = CASES[name]
    status = case["response"]["status"]
    body = case["response"]["json"]
    raw = _answer(case)
    verify = getattr(MockServerClient("127.0.0.1", port), CHECKS[_endpoint(case)][0])
    if status == 202:
        result = verify(case["request"]["body"])
        assert (result.status, result.passed, result.body) == (202, True, body)
    else:
        expected = MockServerVerificationError if status == 406 else MockServerServerError
        with pytest.raises(expected) as raised:
            verify(case["request"]["body"])
        assert isinstance(raised.value, MockServerVerificationError) is (status == 406)
        assert isinstance(raised.value, AssertionError) is (status == 406)
        assert raised.value.status == status
        assert raised.value.body == raw
        assert str(raised.value) == (_verdict_text(body, raw) if status == 406 else _server_text(body, raw))
    _assert_sent(case)


@pytest.mark.parametrize("name", VERIFY_CASES)
async def test_async_client_sends_and_decodes_the_same(port, name):
    case = CASES[name]
    status = case["response"]["status"]
    _answer(case)
    check = getattr(AsyncMockServerClient("127.0.0.1", port), CHECKS[_endpoint(case)][1])
    if status in (202, 406):
        result = await check(case["request"]["body"])
        assert (result.status, result.passed, result.body) == (status, status == 202, case["response"]["json"])
        assert result.text == case["response"]["json"]["text"]
    else:
        with pytest.raises(MockServerServerError):
            await check(case["request"]["body"])
    _assert_sent(case)


@pytest.mark.parametrize("name", [n for n in VERIFY_CASES if CASES[n]["response"]["status"] == 406])
async def test_async_verify_raises_with_the_verdicts_text(port, name):
    case = CASES[name]
    raw = _answer(case)
    verify = getattr(AsyncMockServerClient("127.0.0.1", port), CHECKS[_endpoint(case)][0])
    with pytest.raises(MockServerVerificationError) as raised:
        await verify(case["request"]["body"])
    assert str(raised.value) == case["response"]["json"]["text"]
    assert raised.value.body == raw


def test_explain_agent_run_returns_the_summary(port):
    case = CASES["explainAgentRun"]
    _answer(case)
    assert MockServerClient("127.0.0.1", port).explain_agent_run(case["request"]["body"]) == case["response"]["json"]
    _assert_sent(case)


async def test_async_explain_agent_run_returns_the_summary(port):
    case = CASES["explainAgentRun"]
    _answer(case)
    summary = await AsyncMockServerClient("127.0.0.1", port).explain_agent_run(case["request"]["body"])
    assert summary == case["response"]["json"]


def test_an_inconclusive_run_raises_with_the_verdicts_text(port):
    case = CASES["verifyAgentRun-inconclusive"]
    raw = _answer(case)
    with pytest.raises(MockServerVerificationError) as raised:
        MockServerClient("127.0.0.1", port).verify_agent_run(case["request"]["body"])
    assert str(raised.value) == case["response"]["json"]["text"]
    assert str(raised.value).startswith("INCONCLUSIVE: ")
    assert raised.value.body == raw


def test_an_inconclusive_cost_budget_raises_and_checks_as_not_passed(port):
    case = CASES["verifyCostBudget-inconclusive"]
    raw = _answer(case)
    client = MockServerClient("127.0.0.1", port)
    with pytest.raises(MockServerVerificationError) as raised:
        client.verify_cost_budget(case["request"]["body"])
    assert str(raised.value).startswith("INCONCLUSIVE:")
    assert raised.value.body == raw
    assert raised.value.problems[0]["kind"] == "INCOMPLETE_EVIDENCE"
    _answer(case)
    result = client.check_cost_budget(case["request"]["body"])
    assert result.result == "INCONCLUSIVE"
    assert result.passed is False
    assert result.problems[0]["hint"] == case["response"]["json"]["problems"][0]["hint"]
    assert result.body["withinBudget"] is True


def test_a_failed_tool_call_raises_with_the_verdicts_text_not_its_message_field(port):
    case = CASES["verifyToolCall-fail"]
    _answer(case)
    with pytest.raises(MockServerVerificationError) as raised:
        MockServerClient("127.0.0.1", port).verify_tool_call(case["request"]["body"])
    assert str(raised.value) == case["response"]["json"]["text"]
    assert str(raised.value).startswith("FAIL: cancel was not called\n- ")


def test_a_406_with_no_text_raises_with_the_whole_body(port):
    raw = json.dumps({"result": "FAIL", "passed": False, "message": "older wording"})
    _Handler.answer = (406, raw)
    with pytest.raises(MockServerVerificationError) as raised:
        MockServerClient("127.0.0.1", port).verify_tool_call({"toolName": "cancel"})
    assert str(raised.value) == raw
    assert raised.value.body == raw
    assert raised.value.status == 406


def test_an_empty_406_raises_as_http_406(port):
    _Handler.answer = (406, "")
    with pytest.raises(MockServerVerificationError) as raised:
        MockServerClient("127.0.0.1", port).verify_agent_run({})
    assert str(raised.value) == "HTTP 406"


@pytest.mark.parametrize("method", ["verify_agent_run", "check_agent_run"])
def test_an_invalid_check_raises_the_servers_400(port, method):
    case = CASES["verifyAgentRun-partial-run"]
    _answer(case)
    with pytest.raises(MockServerServerError) as raised:
        getattr(MockServerClient("127.0.0.1", port), method)(case["request"]["body"])
    assert raised.value.status == 400
    assert str(raised.value) == case["response"]["json"]["text"]
    assert raised.value.kind == "INVALID_REQUEST"


def test_a_newer_servers_verdict_is_kept_whole_and_not_passed(port):
    case = CASES["verifyAgentRun-newer-server"]
    _answer(case)
    result = MockServerClient("127.0.0.1", port).check_agent_run(case["request"]["body"])
    assert result.passed is False
    assert result.result == "PARTIAL"
    assert result.text.startswith("PARTIAL: ")
    assert result.problems[1]["kind"] == "LOOPED_TOOL"
    assert result.body["result"] == "PARTIAL"
    assert result.body["problems"][1]["kind"] == "LOOPED_TOOL"
    assert result.body["problems"][0]["severity"] == "HIGH"
    assert result.body["observed"]["retries"] == 1
    assert result.body["confidence"] == 0.4


@pytest.mark.parametrize("method", ["verify_agent_run", "check_agent_run"])
def test_a_200_is_not_a_pass(port, method):
    _Handler.answer = (200, "")
    with pytest.raises(MockServerServerError) as raised:
        getattr(MockServerClient("127.0.0.1", port), method)({})
    assert not isinstance(raised.value, MockServerVerificationError)
    assert raised.value.status == 200
    assert str(raised.value) == "HTTP 200"


def test_a_406_that_is_not_json_raises_with_the_body(port):
    _Handler.answer = (406, "not a verdict")
    with pytest.raises(MockServerServerError) as raised:
        MockServerClient("127.0.0.1", port).check_agent_run({})
    assert raised.value.status == 406
    assert str(raised.value) == "not a verdict"


def _empty_and_zero_call(client, case: dict):
    _Handler.requests = []
    if case["check"] == "explainAgentRun":
        _Handler.answer = (200, "{}")
        return client.explain_agent_run(json.loads(json.dumps(case["body"])))
    _Handler.answer = (202, json.dumps({"result": "PASS", "passed": True, "problems": []}))
    return getattr(client, CHECKS[case["check"]][1])(json.loads(json.dumps(case["body"])))


def _assert_sent_as_written(case: dict) -> None:
    assert len(_Handler.requests) == 1
    assert _Handler.requests[0]["path"] == "/mockserver/llm/" + case["check"]
    assert json.loads(_Handler.requests[0]["body"]) == case["body"]


@pytest.mark.parametrize("case", EMPTY_AND_ZERO, ids=[c["name"] for c in EMPTY_AND_ZERO])
def test_empty_and_zero_values_are_sent_as_written(port, case):
    _empty_and_zero_call(MockServerClient("127.0.0.1", port), case)
    _assert_sent_as_written(case)


@pytest.mark.parametrize("case", EMPTY_AND_ZERO, ids=[c["name"] for c in EMPTY_AND_ZERO])
async def test_async_empty_and_zero_values_are_sent_as_written(port, case):
    await _empty_and_zero_call(AsyncMockServerClient("127.0.0.1", port), case)
    _assert_sent_as_written(case)
