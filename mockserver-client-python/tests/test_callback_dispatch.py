"""How callbacks are dispatched: off the client's event loop, and with large frames."""

from __future__ import annotations

import asyncio
import concurrent.futures
import json
import threading
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from unittest.mock import AsyncMock

import pytest

from mockserver import HttpRequest, HttpResponse, MockServerClient
from mockserver.exceptions import MockServerError
from mockserver.models import KeyToMultiValue
from mockserver.websocket_client import (
    TYPE_CLIENT_ID_DTO,
    TYPE_HTTP_REQUEST,
    TYPE_HTTP_RESPONSE,
    WEB_SOCKET_CORRELATION_ID_HEADER_NAME,
    MockServerWebSocketClient,
)


@pytest.fixture
def control_plane():
    """A stand-in MockServer control plane that records each request path."""
    paths: list[str] = []

    class Handler(BaseHTTPRequestHandler):
        def do_PUT(self):
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            paths.append(self.path)
            self.send_response(200)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield server.server_address[1], paths
    server.shutdown()
    server.server_close()


def _request_message(path: str = "/callback", body: str | None = None) -> str:
    request = HttpRequest(
        method="POST",
        path=path,
        body=body,
        headers=[KeyToMultiValue(name=WEB_SOCKET_CORRELATION_ID_HEADER_NAME, values=["corr-1"])],
    )
    return json.dumps({"type": TYPE_HTTP_REQUEST, "value": json.dumps(request.to_dict())})


def _dispatch_on_client_loop(client: MockServerClient, ws: MockServerWebSocketClient, message: str):
    future = asyncio.run_coroutine_threadsafe(ws._handle_message(message), client._loop)
    try:
        return future.result(timeout=5)
    except concurrent.futures.TimeoutError:
        # the loop is wedged, so close() would hang too: leave the daemon thread
        pytest.fail("the callback deadlocked the client's event loop")


def test_sync_callback_can_call_the_sync_client(control_plane):
    port, paths = control_plane
    client = MockServerClient("127.0.0.1", port)
    ws = MockServerWebSocketClient()
    ws._ws = AsyncMock()

    def callback(request):
        client.reset()
        return HttpResponse(status_code=201)

    ws.register_response_callback(callback)

    _dispatch_on_client_loop(client, ws, _request_message())

    assert paths == ["/mockserver/reset"]
    sent = json.loads(ws._ws.send.call_args[0][0])
    assert sent["type"] == TYPE_HTTP_RESPONSE
    assert json.loads(sent["value"])["statusCode"] == 201
    client.close()


def test_slow_sync_callback_does_not_stall_control_plane_calls(control_plane):
    port, paths = control_plane
    client = MockServerClient("127.0.0.1", port)
    ws = MockServerWebSocketClient()
    ws._ws = AsyncMock()
    release = threading.Event()

    def callback(request):
        release.wait(5)
        return HttpResponse(status_code=200)

    ws.register_response_callback(callback)
    pending = asyncio.run_coroutine_threadsafe(ws._handle_message(_request_message()), client._loop)
    try:
        done = threading.Event()

        def reset_from_test_thread():
            client.reset()
            done.set()

        threading.Thread(target=reset_from_test_thread, daemon=True).start()
        assert done.wait(3), "a control-plane call waited for a blocked callback"
        assert paths == ["/mockserver/reset"]
    finally:
        release.set()
    pending.result(timeout=5)
    client.close()


def test_sync_client_called_on_its_own_loop_raises_instead_of_hanging(control_plane):
    port, _ = control_plane
    client = MockServerClient("127.0.0.1", port)

    async def async_callback():
        client.reset()

    future = asyncio.run_coroutine_threadsafe(async_callback(), client._loop)
    try:
        with pytest.raises(MockServerError, match="event loop"):
            future.result(timeout=5)
    except concurrent.futures.TimeoutError:
        pytest.fail("calling the sync client on its own loop deadlocked")
    client.close()


@pytest.mark.asyncio
async def test_async_callback_still_runs_on_the_event_loop():
    ws = MockServerWebSocketClient()
    ws._ws = AsyncMock()
    seen_loops = []

    async def callback(request):
        seen_loops.append(asyncio.get_running_loop())
        return HttpResponse(status_code=200)

    ws.register_response_callback(callback)
    await ws._handle_message(_request_message())

    assert seen_loops == [asyncio.get_running_loop()]
    ws._ws.send.assert_called_once()


@pytest.mark.asyncio
async def test_callback_request_larger_than_one_mebibyte_is_answered():
    from websockets.asyncio.server import serve

    body = "x" * (2 * 1024 * 1024)
    replies: asyncio.Queue = asyncio.Queue()

    async def handler(connection):
        await connection.send(
            json.dumps({"type": TYPE_CLIENT_ID_DTO, "value": json.dumps({"clientId": "big"})})
        )
        await connection.send(_request_message(body=body))
        try:
            replies.put_nowait(await connection.recv())
        except Exception as exc:  # noqa: BLE001 - surface the close to the test
            replies.put_nowait(exc)
        await connection.wait_closed()

    received_lengths = []

    def callback(request):
        received_lengths.append(len(request.body))
        return HttpResponse(status_code=200, body="ok")

    async with serve(handler, "127.0.0.1", 0) as server:
        port = server.sockets[0].getsockname()[1]
        ws = MockServerWebSocketClient()
        ws.register_response_callback(callback)
        await ws.connect("127.0.0.1", port)
        ws._listen_task = asyncio.create_task(ws.listen())
        try:
            reply = await asyncio.wait_for(replies.get(), timeout=10)
        finally:
            await ws.close()

    assert not isinstance(reply, Exception), f"connection dropped instead: {reply!r}"
    assert json.loads(reply)["type"] == TYPE_HTTP_RESPONSE
    assert received_lengths == [len(body)]


@pytest.mark.integration
class TestCallbacksAgainstAServer:
    def test_sync_callback_can_call_the_client(self, mockserver_client, mockserver_host, mockserver_port):
        # its own client, not the fixture's: a deadlocked one would hang close()
        client = MockServerClient(mockserver_host, mockserver_port)
        calls = []

        def callback(request):
            calls.append(client.retrieve_recorded_requests(HttpRequest(path="/reentrant")))
            return HttpResponse(status_code=200, body="from callback")

        client.when(HttpRequest(path="/reentrant")).respond(callback)

        url = f"http://{mockserver_host}:{mockserver_port}/reentrant"
        try:
            with urllib.request.urlopen(url, timeout=15) as resp:
                body = resp.read()
        except OSError as exc:
            pytest.fail(f"the callback never answered, so it deadlocked the client: {exc}")
        assert body == b"from callback"
        assert len(calls) == 1
        client.close()

    def test_callback_receives_a_request_body_over_one_mebibyte(
        self, mockserver_client, mockserver_host, mockserver_port
    ):
        body = "y" * (2 * 1024 * 1024)
        def callback(request):
            text = request.body if isinstance(request.body, str) else request.body.string
            return HttpResponse(status_code=200, body=str(len(text)))

        mockserver_client.when(HttpRequest(method="POST", path="/large")).respond(callback)

        request = urllib.request.Request(
            f"http://{mockserver_host}:{mockserver_port}/large",
            data=body.encode(),
            method="POST",
            headers={"Content-Type": "text/plain"},
        )
        with urllib.request.urlopen(request, timeout=30) as resp:
            assert resp.read().decode() == str(len(body))
