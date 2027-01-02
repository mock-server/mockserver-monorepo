"""Every case in test-fixtures/errors, answered as a 10.x server answers it
(JSON, because the client asks for it) and as an older server does (text),
reaches the caller as the same error with the server's own words."""

from __future__ import annotations

import json
import socket
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

from mockserver import (
    HttpRequest,
    HttpResponse,
    MockServerClient,
    MockServerConnectionError,
    MockServerError,
    MockServerServerError,
    MockServerVerificationError,
)
from mockserver.exceptions import MAX_ERROR_BODY

FIXTURES = Path(__file__).resolve().parents[2] / "test-fixtures" / "errors"
CASES = [json.loads(p.read_text(encoding="utf-8")) for p in sorted(FIXTURES.glob("*.json"))]


VERIFY_OPERATIONS = ("PUT /mockserver/verify", "PUT /mockserver/verifySequence")


def _operation(case: dict) -> str:
    if "operation" in case:
        return case["operation"]
    request = case["request"]
    return f"{request['method']} {request['path'].split('?', 1)[0]}"


class _Handler(BaseHTTPRequestHandler):
    answer: tuple[int, str, str] = (200, "text/plain", "")
    accepts: list[str | None] = []

    def _answer(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        _Handler.accepts.append(self.headers.get("Accept"))
        status, content_type, body = _Handler.answer
        data = body.encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_GET = do_PUT = do_POST = do_DELETE = do_PATCH = _answer

    def log_message(self, *args):
        pass


@pytest.fixture(scope="module")
def server():
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    yield httpd.server_address[1]
    httpd.shutdown()
    httpd.server_close()


@pytest.fixture
def client(server):
    c = MockServerClient("127.0.0.1", server)
    yield c
    c.close()


def _call(client: MockServerClient, case: dict):
    """The real call for the operations that have one; for any other operation,
    ``reset``, which turns every answer from 400 up into a server error, stands
    in, since the case proves how the client shows an error, not the route."""
    operation = _operation(case)
    if operation == "PUT /mockserver/expectation":
        client.when(HttpRequest(path="/orders")).respond(HttpResponse(status_code=200))
    elif operation == "PUT /mockserver/verify":
        client.verify(HttpRequest(method="GET", path="/orders"))
    elif operation == "PUT /mockserver/verifySequence":
        client.verify_sequence(HttpRequest(path="/login"), HttpRequest(path="/orders"))
    else:
        client.reset()


def _is_failed_verification(case: dict) -> bool:
    return case["response"]["status"] == 406 and _operation(case) in VERIFY_OPERATIONS


def test_fixtures_are_present():
    assert CASES


@pytest.mark.parametrize("case", CASES, ids=[c["description"] for c in CASES])
def test_json_error_carries_the_servers_text(client, case):
    expected = case["response"]
    body = json.dumps(expected["json"])
    _Handler.answer = (expected["status"], "application/json; charset=utf-8", body)

    with pytest.raises(MockServerError) as raised:
        _call(client, case)

    assert _Handler.accepts[-1] == "application/json"
    error = raised.value
    assert str(error) == expected["json"]["text"]
    if _is_failed_verification(case):
        assert isinstance(error, MockServerVerificationError)
        assert isinstance(error, AssertionError)
    else:
        assert type(error) is MockServerServerError
        assert error.status == expected["status"]
        assert error.kind == expected["json"]["kind"]
        assert error.fix == expected["json"].get("fix")
        assert error.body == body
        assert json.loads(error.body) == expected["json"]
        assert error.problems == expected["json"].get("problems", [])


@pytest.mark.parametrize("case", CASES, ids=[c["description"] for c in CASES])
def test_text_error_from_an_older_server_is_used_as_sent(client, case):
    expected = case["response"]
    _Handler.answer = (expected["status"], expected["contentTypeWithoutAccept"], expected["text"])

    with pytest.raises(MockServerError) as raised:
        _call(client, case)

    error = raised.value
    assert str(error) == expected["text"]
    if _is_failed_verification(case):
        assert isinstance(error, MockServerVerificationError)
    else:
        assert type(error) is MockServerServerError
        assert error.status == expected["status"]
        assert error.kind is None
        assert error.problems == []
        assert error.fix is None
        assert error.body == expected["text"]


def test_an_error_with_no_body_names_the_status(client):
    _Handler.answer = (404, "text/plain", "")

    with pytest.raises(MockServerServerError) as raised:
        client.verify(HttpRequest(path="/orders"))

    assert str(raised.value) == "HTTP 404"
    assert raised.value.status == 404
    assert raised.value.body == ""


def test_an_older_servers_json_error_field_is_the_message(client):
    _Handler.answer = (403, "application/json", '{"error":"load generation not enabled"}')

    with pytest.raises(MockServerServerError) as raised:
        client.start_load_scenarios("smoke")

    assert str(raised.value) == "load generation not enabled"
    assert raised.value.status == 403
    assert raised.value.kind is None


def test_a_verify_answered_200_is_a_server_error_not_a_pass(client):
    _Handler.answer = (200, "text/plain", "")

    with pytest.raises(MockServerServerError) as raised:
        client.verify(HttpRequest(path="/orders"))

    assert type(raised.value) is MockServerServerError
    assert not isinstance(raised.value, MockServerVerificationError)
    assert raised.value.status == 200
    assert str(raised.value) == "HTTP 200"


def test_a_long_error_body_is_cut_with_a_marker(client):
    _Handler.answer = (500, "text/plain", "x" * (MAX_ERROR_BODY + 10))

    with pytest.raises(MockServerServerError) as raised:
        client.verify(HttpRequest(path="/orders"))

    expected = "x" * MAX_ERROR_BODY + "\n[truncated by the client]"
    assert str(raised.value) == expected
    assert raised.value.body == expected


def test_an_error_body_of_exactly_the_cap_is_kept_unchanged(client):
    _Handler.answer = (500, "text/plain", "x" * MAX_ERROR_BODY)

    with pytest.raises(MockServerServerError) as raised:
        client.verify(HttpRequest(path="/orders"))

    assert str(raised.value) == "x" * MAX_ERROR_BODY
    assert raised.value.body == "x" * MAX_ERROR_BODY


def test_a_connection_failure_is_not_a_server_error():
    probe = socket.socket()
    probe.bind(("127.0.0.1", 0))
    free_port = probe.getsockname()[1]
    probe.close()
    unreachable = MockServerClient("127.0.0.1", free_port)
    try:
        with pytest.raises(MockServerConnectionError) as raised:
            unreachable.verify(HttpRequest(path="/orders"))
        assert not isinstance(raised.value, MockServerServerError)
        assert not isinstance(raised.value, AssertionError)
    finally:
        unreachable.close()
