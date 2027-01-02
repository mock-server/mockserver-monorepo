"""A key a model does not know is kept by from_dict and sent back, as written, by to_dict.

The server decides whether a field is allowed (and names a mistyped one with a "did you mean"
hint), so the client must send what the caller wrote instead of silently dropping it.
"""

from __future__ import annotations

import json
import threading
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest

from mockserver import MockServerClient, MockServerServerError
from mockserver._unknown_fields import preserve_unknown_fields, unknown_fields
from mockserver.llm import HttpLlmResponse
from mockserver.models import (
    Body,
    DateTimeMatcher,
    Expectation,
    HttpRequest,
    HttpResponse,
    JsonRpcBody,
    LoadScenario,
    Times,
    Verification,
)


class TestTopLevelTypo:
    def test_mistyped_request_field_is_sent_as_written(self):
        assert HttpRequest.from_dict({"paht": "/x"}).to_dict() == {"paht": "/x"}

    def test_known_field_beside_the_typo_is_sent_as_before(self):
        request = HttpRequest.from_dict({"method": "GET", "paht": "/x"})
        assert request.method == "GET"
        assert request.path is None
        assert request.to_dict() == {"method": "GET", "paht": "/x"}

    def test_mistyped_expectation_field_is_sent_as_written(self):
        expectation = Expectation.from_dict({"httpRequest": {"path": "/x"}, "tiems": {"remainingTimes": 1}})
        wire = expectation.to_dict()
        assert wire["httpRequest"] == {"path": "/x"}
        assert wire["tiems"] == {"remainingTimes": 1}


class TestNestedTypo:
    def test_typos_at_every_level_reach_the_wire(self):
        expectation = Expectation.from_dict({
            "httpRequest": {"paht": "/x", "method": "GET"},
            "httpResponse": {"statusCode": 201, "bdoy": "hello"},
            "times": {"remainingTimes": 2, "unlimted": False},
        })
        wire = expectation.to_dict()
        assert wire["httpRequest"] == {"method": "GET", "paht": "/x"}
        assert wire["httpResponse"] == {"statusCode": 201, "bdoy": "hello"}
        assert wire["times"] == {"remainingTimes": 2, "unlimted": False}

    def test_typo_in_a_typed_body_is_kept(self):
        request = HttpRequest.from_dict({"body": {"type": "STRING", "string": "a", "sbuString": True}})
        assert isinstance(request.body, Body)
        assert request.to_dict()["body"] == {"type": "STRING", "string": "a", "sbuString": True}

    def test_typo_in_a_body_the_reader_builds_directly_is_kept(self):
        request = HttpRequest.from_dict({"body": {"type": "JSON_RPC", "method": "m", "paramSchema": "{}"}})
        assert isinstance(request.body, JsonRpcBody)
        assert request.to_dict()["body"] == {"type": "JSON_RPC", "method": "m", "paramSchema": "{}"}

    def test_body_with_a_mistyped_type_key_stays_the_dict_written(self):
        request = HttpRequest.from_dict({"body": {"tpye": "STRING", "string": "a"}})
        assert request.to_dict()["body"] == {"tpye": "STRING", "string": "a"}
        assert type(request.body) is dict

    def test_typo_in_a_verification_is_kept(self):
        verification = Verification.from_dict({"httpRequest": {"paht": "/x"}, "times": {"atLeast": 1, "atMots": 2}})
        wire = verification.to_dict()
        assert wire["httpRequest"] == {"paht": "/x"}
        assert wire["times"]["atMots"] == 2

    def test_typo_in_an_llm_response_is_kept(self):
        response = HttpLlmResponse.from_dict({"provider": "OPENAI", "completion": {"text": "hi", "txet": "x"}})
        assert response.to_dict()["completion"]["txet"] == "x"

    def test_typo_in_a_frozen_model_is_kept_and_survives_a_with_call(self):
        matcher = DateTimeMatcher.from_dict({"before": "now", "zoen": "UTC"})
        assert matcher.to_dict() == {"before": "now", "zoen": "UTC"}
        assert matcher.with_zone("Z").to_dict() == {"before": "now", "zone": "Z", "zoen": "UTC"}


class TestNoDuplicateNoOverride:
    def test_unknown_key_appears_once_on_the_wire(self):
        text = json.dumps(Expectation.from_dict({"httpRequest": {"paht": "/x"}}).to_dict())
        assert text.count('"paht"') == 1

    def test_unknown_key_never_replaces_a_key_the_model_writes(self):
        @dataclass
        class Model:
            a: int | None = None

            def to_dict(self) -> dict:
                return {"a": self.a, "b": "from the model"}

            @classmethod
            def from_dict(cls, data: dict):
                return cls(a=data.get("a"))

        namespace = {"__name__": Model.__module__, "Model": Model}
        preserve_unknown_fields(namespace)
        model = Model.from_dict({"a": 1, "b": "as written", "c": 3})
        assert model.to_dict() == {"a": 1, "b": "from the model", "c": 3}

    def test_a_key_the_model_changes_is_sent_with_the_new_value(self):
        request = HttpRequest.from_dict({"path": "/x", "paht": "/y"})
        request.path = "/z"
        assert request.to_dict() == {"path": "/z", "paht": "/y"}


class TestNeverInventsAField:
    def _model_reading(self, read):
        @dataclass
        class Model:
            seen: dict | None = None

            def to_dict(self) -> dict:
                return {}

            @classmethod
            def from_dict(cls, data: dict):
                return cls(seen=read(data))

        preserve_unknown_fields({"__name__": Model.__module__, "Model": Model})
        return Model

    @pytest.mark.parametrize("read", [
        lambda d: dict(d),
        lambda d: {**d},
        lambda d: list(d),
        lambda d: [k for k in d.keys()],
        lambda d: dict(d.items()),
        lambda d: d.copy(),
        lambda d: json.loads(json.dumps(d)),
        lambda d: repr(d),
        lambda d: d == {},
    ], ids=["dict", "unpack", "iter", "keys", "items", "copy", "json", "repr", "eq"])
    def test_code_that_sees_the_whole_dict_reads_every_key(self, read):
        model = self._model_reading(read).from_dict({"x": 1, "y": 2})
        assert unknown_fields(model) == {}
        assert model.to_dict() == {}

    def test_a_key_tested_with_in_counts_as_read(self):
        model = self._model_reading(lambda d: "x" in d).from_dict({"x": 1, "y": 2})
        assert unknown_fields(model) == {"y": 2}

    def test_a_well_formed_dict_keeps_nothing(self):
        data = {
            "httpRequest": {"method": "GET", "path": "/x", "headers": [{"name": "A", "values": ["1"]}]},
            "httpResponse": {"statusCode": 200, "body": "ok"},
            "times": {"remainingTimes": 1},
        }
        expectation = Expectation.from_dict(data)
        assert unknown_fields(expectation) == {}
        assert unknown_fields(expectation.http_request) == {}
        assert expectation.to_dict()["httpRequest"] == data["httpRequest"]

    def test_the_callers_dict_is_not_changed(self):
        data = {"paht": "/x", "method": "GET"}
        HttpRequest.from_dict(data).to_dict()
        assert data == {"paht": "/x", "method": "GET"}

    def test_equality_and_repr_are_unchanged(self):
        assert HttpRequest.from_dict({"paht": "/x"}) == HttpRequest()
        assert repr(Times.from_dict({"unlimited": True, "x": 1})) == repr(Times(unlimited=True))


class _Handler(BaseHTTPRequestHandler):
    reply = "[]"
    received: list = []

    def do_PUT(self):
        length = int(self.headers.get("Content-Length", 0))
        _Handler.received.append(self.rfile.read(length).decode("utf-8") if length else "")
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(_Handler.reply.encode("utf-8"))

    def log_message(self, *args):
        pass


@pytest.fixture()
def fake_server():
    server = HTTPServer(("127.0.0.1", 0), _Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    _Handler.received = []
    yield server.server_address[1]
    server.shutdown()
    server.server_close()


class TestServerModelsRoundTrip:
    def test_a_field_the_client_does_not_know_is_sent_back_on_re_upsert(self, fake_server):
        _Handler.reply = json.dumps([{
            "id": "one",
            "httpRequest": {"path": "/x", "newMatcher": {"k": 1}},
            "httpResponse": {"statusCode": 200},
            "futureAction": True,
        }])
        with MockServerClient("127.0.0.1", fake_server) as client:
            retrieved = client.retrieve_active_expectations()
            client.upsert(*retrieved)
        sent = json.loads(_Handler.received[-1])[0]
        assert sent["httpRequest"] == {"path": "/x", "newMatcher": {"k": 1}}
        assert sent["futureAction"] is True
        assert sent["id"] == "one"

    def test_a_server_load_check_field_round_trips(self):
        scenario = LoadScenario.from_dict({
            "name": "s",
            "steps": [{"request": {"path": "/"}, "checks": [{"source": "STATUS", "comparator": "EQ", "value": "200", "valid": True}]}],
        })
        assert scenario.to_dict()["steps"][0]["checks"][0]["valid"] is True


@pytest.mark.integration
class TestLiveServerNamesTheTypo:
    def test_typo_reaches_the_server_and_comes_back_with_a_hint(self, mockserver_client):
        expectation = Expectation.from_dict({"httpRequest": {"paht": "/x"}, "httpResponse": {"statusCode": 200}})
        with pytest.raises(MockServerServerError) as raised:
            mockserver_client.upsert(expectation)
        error = raised.value
        assert error.status == 400
        assert error.kind == "INVALID_EXPECTATION"
        # upsert sends a list, so the server locates the field in its first element.
        problem = next(p for p in error.problems if p.get("location") in ("$.httpRequest.paht", "$[0].httpRequest.paht"))
        assert "did you mean" in problem.get("hint", "")
        assert '"path"' in problem["hint"]

    def test_a_retrieved_expectation_upserts_again(self, mockserver_client):
        mockserver_client.upsert(Expectation(
            http_request=HttpRequest(method="POST", path="/again"),
            http_response=HttpResponse(status_code=201, body="x"),
            times=Times(remaining_times=3),
        ))
        retrieved = mockserver_client.retrieve_active_expectations()
        assert mockserver_client.upsert(*retrieved)
