"""Tests for the shipped pytest plugin (``mockserver.pytest_plugin``)."""

from __future__ import annotations

import re
import socket
import threading
import time

import pytest

from mockserver import pytest_plugin


def _is_pytest_fixture(obj) -> bool:
    # pytest marks fixtures differently across versions: older releases attach a
    # ``_pytestfixturefunction`` marker to the wrapped function, while pytest 8/9
    # return a dedicated ``FixtureFunctionDefinition`` wrapper object.
    return (
        hasattr(obj, "_pytestfixturefunction")
        or "fixture" in type(obj).__name__.lower()
    )


def test_plugin_exposes_expected_fixtures():
    # the plugin must expose the documented fixtures so pip-installed users can
    # request them without any conftest wiring
    for name in ("mockserver", "mockserver_host", "mockserver_port", "mockserver_server"):
        fixture = getattr(pytest_plugin, name)
        assert _is_pytest_fixture(fixture), f"{name} must be a pytest fixture"


def test_find_free_port_returns_valid_port():
    port = pytest_plugin._find_free_port()
    assert isinstance(port, int)
    assert 1 <= port <= 65535


def test_wait_for_mockserver_times_out_on_dead_port():
    dead_port = pytest_plugin._find_free_port()
    with pytest.raises(RuntimeError, match="did not become ready"):
        pytest_plugin._wait_for_mockserver("127.0.0.1", dead_port, timeout=0.5)


@pytest.mark.integration
def test_mockserver_fixture_round_trip(mockserver, mockserver_server):
    """End-to-end check: the fixture yields a live client that mocks + verifies.

    Runs only when a server is reachable (``MOCKSERVER_HOST``/``MOCKSERVER_PORT``)
    or a self-contained binary can be launched.

    Uses the plugin's own ``mockserver_server`` tuple (not ``mockserver_host`` /
    ``mockserver_port``, which a project ``conftest.py`` may legitimately override)
    so the HTTP call targets the very server the ``mockserver`` client is bound to.
    """
    import urllib.request

    from mockserver import HttpRequest, HttpResponse

    host, port = mockserver_server

    mockserver.when(HttpRequest(path="/plugin-check")).respond(
        HttpResponse(status_code=200, body="ok")
    )

    url = f"http://{host}:{port}/plugin-check"
    with urllib.request.urlopen(url, timeout=5) as resp:
        assert resp.status == 200
        assert resp.read().decode("utf-8") == "ok"

    mockserver.verify(HttpRequest(path="/plugin-check"))


class _FakeMockServer:
    """An in-process stand-in for a MockServer listening on *port*.

    Like any MockServer it answers ``PUT /mockserver/status``; it answers a
    liveness path only when started with one.
    """

    def __init__(self, port: int, liveness_path: str | None = None) -> None:
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

        owner = self

        class Handler(BaseHTTPRequestHandler):
            def _answer(self, ok: bool) -> None:
                self.rfile.read(int(self.headers.get("Content-Length") or 0))
                body = f'{{"ports":[{owner.port}]}}'.encode() if ok else b""
                self.send_response(200 if ok else 404)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_PUT(self):
                self._answer(self.path == "/mockserver/status")

            def do_GET(self):
                self._answer(liveness_path is not None and self.path == liveness_path)

            def log_message(self, *args):
                pass

        self._server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
        self.port = self._server.server_address[1]
        threading.Thread(target=self._server.serve_forever, daemon=True).start()

    def close(self) -> None:
        self._server.shutdown()
        self._server.server_close()


class _FakeProcess:
    """A launched child: serving on its port, or exited with 1 when it could not bind."""

    def __init__(self, server: _FakeMockServer | None) -> None:
        self._server = server
        self.returncode = None if server else 1

    def stop(self, timeout: float = 10.0) -> int:
        if self._server:
            self._server.close()
            self._server = None
            self.returncode = 0
        return self.returncode


def _fake_launcher(started_ports: list):
    """A ``launcher.start`` stand-in whose child binds the port or exits."""

    def start(port, version=None, *, extra_args=None, log=True):
        liveness = None
        for arg in extra_args or []:
            if arg.startswith("-Dmockserver.livenessHttpGetPath="):
                liveness = arg.split("=", 1)[1]
        started_ports.append(port)
        try:
            return _FakeProcess(_FakeMockServer(port, liveness))
        except OSError:
            return _FakeProcess(None)

    return start


def _real_free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


_INNER_TEST = """
def test_reports_port(mockserver_server):
    print("YIELDED_PORT=%d" % mockserver_server[1])
"""


def test_fixture_does_not_adopt_another_server_on_its_port(pytester, monkeypatch):
    import mockserver.launcher

    other = _FakeMockServer(0)
    try:
        # the first "free" port is the one the other server already holds
        guesses = iter([other.port])
        monkeypatch.setattr(pytest_plugin, "_find_free_port", lambda: next(guesses, None) or _real_free_port())
        started_ports: list = []
        monkeypatch.setattr(mockserver.launcher, "start", _fake_launcher(started_ports))
        monkeypatch.delenv("MOCKSERVER_HOST", raising=False)
        monkeypatch.delenv("MOCKSERVER_PORT", raising=False)

        pytester.makepyfile(_INNER_TEST)
        result = pytester.runpytest("-s", "-p", "no:cacheprovider")
    finally:
        other.close()

    result.assert_outcomes(passed=1)
    yielded = re.search(r"YIELDED_PORT=(\d+)", result.stdout.str())
    assert yielded, result.outlines
    assert int(yielded.group(1)) != other.port, (
        "the fixture adopted the server already on its port as its own"
    )
    assert started_ports[0] == other.port and len(started_ports) == 2


def test_fixture_fails_fast_when_the_server_keeps_exiting(pytester, monkeypatch):
    import mockserver.launcher

    monkeypatch.setattr(
        mockserver.launcher,
        "start",
        lambda port, version=None, *, extra_args=None, log=True: _FakeProcess(None),
    )
    monkeypatch.delenv("MOCKSERVER_HOST", raising=False)
    monkeypatch.delenv("MOCKSERVER_PORT", raising=False)

    pytester.makepyfile(_INNER_TEST)
    began = time.monotonic()
    result = pytester.runpytest("-p", "no:cacheprovider")
    elapsed = time.monotonic() - began

    result.assert_outcomes(errors=1)
    result.stdout.fnmatch_lines(["*MockServer exited before it was ready*"])
    assert elapsed < 30, f"took {elapsed:.0f}s to notice the server had exited"
