"""A header, query, path-parameter or cookie matcher is sent back no looser than it was read.

A value the client cannot fit into the map form (a cookie written as a list entry, or an entry
with a mistyped key) must not become "" or an empty list: MockServer reads those as "any value",
so the mock would silently match more than the caller wrote.
"""

from __future__ import annotations

import urllib.error
import urllib.request

import pytest

from mockserver import MockServerServerError
from mockserver.models import Expectation, HttpRequest, HttpResponse

SCHEMA_A = {"schema": {"type": "string", "enum": ["a"]}}


def _request_dict(http_request: dict) -> dict:
    return Expectation.from_dict({"httpRequest": http_request, "httpResponse": {}}).to_dict()["httpRequest"]


class TestCookieListForm:
    def test_list_form_cookie_value_is_kept(self):
        assert _request_dict({"cookies": [{"name": "c", "value": "a"}]})["cookies"] == {"c": "a"}

    def test_list_form_cookie_schema_is_kept(self):
        assert _request_dict({"cookies": [{"name": "c", "value": SCHEMA_A}]})["cookies"] == {"c": SCHEMA_A}

    def test_list_form_cookie_with_a_mistyped_value_object_is_kept(self):
        assert _request_dict({"cookies": [{"name": "c", "value": {"vaule": "a"}}]})["cookies"] == {"c": {"vaule": "a"}}

    def test_list_form_cookie_entry_with_a_typo_is_sent_as_written(self):
        assert _request_dict({"cookies": [{"name": "c", "vaule": "a"}]})["cookies"] == [{"name": "c", "vaule": "a"}]

    def test_constructor_list_form_cookie_entry_with_a_typo_is_sent_as_written(self):
        request = HttpRequest(path="/p", cookies=[{"name": "c", "vaule": "a"}])
        assert request.to_dict()["cookies"] == [{"name": "c", "vaule": "a"}]

    def test_other_cookies_beside_a_mistyped_entry_keep_their_values(self):
        sent = _request_dict({"cookies": [{"name": "c", "vaule": "a"}, {"name": "d", "value": SCHEMA_A}]})["cookies"]
        assert sent == [{"name": "c", "vaule": "a"}, {"name": "d", "value": SCHEMA_A}]

    def test_list_form_response_cookie_value_is_kept(self):
        response = HttpResponse.from_dict({"cookies": [{"name": "session", "value": "abc"}]})
        assert response.to_dict()["cookies"] == {"session": "abc"}

    def test_map_form_cookies_are_sent_as_before(self):
        cookies = {"c": "a", "d": {"not": True, "value": "b"}, "e": SCHEMA_A, "f": {"after": "now -1 hours"}}
        assert _request_dict({"cookies": cookies})["cookies"] == cookies


class TestPathParameterListForm:
    def test_list_form_entry_with_a_typo_is_sent_as_written(self):
        sent = _request_dict({"path": "/p/{id}", "pathParameters": [{"name": "id", "vaules": ["a"]}]})
        assert sent["pathParameters"] == {"id": {"vaules": ["a"], "values": []}}

    def test_constructor_list_form_entry_with_a_typo_is_sent_as_written(self):
        request = HttpRequest(path="/p/{id}", path_parameters=[{"name": "id", "vaules": ["a"]}])
        assert request.to_dict()["pathParameters"] == {"id": {"vaules": ["a"], "values": []}}

    def test_a_nottable_name_is_sent_in_the_list_form(self):
        entry = {"name": {"not": True, "value": "id"}, "values": ["a"]}
        assert _request_dict({"path": "/p/{id}", "pathParameters": [entry]})["pathParameters"] == [entry]

    def test_plain_list_form_is_still_sent_as_a_map(self):
        sent = _request_dict({"path": "/p/{id}", "pathParameters": [{"name": "id", "values": [SCHEMA_A]}]})
        assert sent["pathParameters"] == {"id": [SCHEMA_A]}


FIELDS = {"headers": "X", "queryStringParameters": "q", "pathParameters": "id"}


class TestParameterStyleObjectForm:
    @pytest.mark.parametrize("field,key", FIELDS.items())
    def test_an_entry_with_a_parameter_style_is_sent_as_written(self, field, key):
        collection = {key: {"parameterStyle": "FORM", "values": ["a", SCHEMA_A]}, "other": ["z"]}
        assert _request_dict({"path": "/p/{id}", field: collection})[field] == collection

    @pytest.mark.parametrize("field,key", FIELDS.items())
    def test_a_parameter_style_entry_beside_key_match_style_is_sent_as_written(self, field, key):
        collection = {"keyMatchStyle": "MATCHING_KEY", key: {"parameterStyle": "FORM", "values": ["a"]}}
        assert _request_dict({"path": "/p/{id}", field: collection})[field] == collection

    @pytest.mark.parametrize("field,key", FIELDS.items())
    def test_a_typo_in_a_parameter_style_entry_is_sent_as_written(self, field, key):
        sent = _request_dict({"path": "/p/{id}", field: {key: {"parameterStyle": "FORM", "vaules": ["a"]}}})[field]
        assert sent == {key: {"parameterStyle": "FORM", "vaules": ["a"], "values": []}}

    def test_the_entry_given_to_the_constructor_is_sent_as_written(self):
        request = HttpRequest(query_string_parameters={"q": {"parameterStyle": "PIPE_DELIMITED", "values": ["a"]}})
        sent = request.to_dict()["queryStringParameters"]
        assert sent == {"q": {"parameterStyle": "PIPE_DELIMITED", "values": ["a"]}}


class TestKeyMatchStyleMapForm:
    @pytest.mark.parametrize("field", ["headers", "query_string_parameters", "path_parameters"])
    def test_an_entry_with_a_typo_is_sent_as_an_object_so_the_server_names_it(self, field):
        request = HttpRequest(**{field: [{"name": "X", "vaules": ["a"]}], f"{field}_key_match_style": "MATCHING_KEY"})
        sent = next(value for value in request.to_dict().values() if isinstance(value, dict))
        assert sent["X"] == {"vaules": ["a"], "values": []}


def _status(host: str, port: int, path: str, cookie: str = "") -> int:
    request = urllib.request.Request(f"http://{host}:{port}{path}", headers={"Cookie": cookie} if cookie else {})
    try:
        with urllib.request.urlopen(request) as response:
            return response.status
    except urllib.error.HTTPError as error:
        return error.code


def _answer_any_other_request_to(client, path: str) -> None:
    """Answers 418 to what the expectation before it does not match, so the status is exact on a server that proxies too."""
    client.upsert(Expectation.from_dict({"httpRequest": {"path": path}, "httpResponse": {"statusCode": 418}}))


@pytest.mark.integration
class TestLiveServerKeepsTheMatcher:
    def test_a_list_form_cookie_schema_still_refuses_other_values(self, mockserver_client, mockserver_url):
        host, port = mockserver_url
        mockserver_client.upsert(Expectation.from_dict({
            "httpRequest": {"path": "/cookie-schema", "cookies": [{"name": "c", "value": SCHEMA_A}]},
            "httpResponse": {"statusCode": 203},
        }))
        _answer_any_other_request_to(mockserver_client, "/cookie-schema")
        assert _status(host, port, "/cookie-schema", "c=a") == 203
        assert _status(host, port, "/cookie-schema", "c=zzz") == 418

    @pytest.mark.parametrize("http_request,typo", [
        ({"path": "/p/{id}", "pathParameters": [{"name": "id", "vaules": ["a"]}]}, "vaules"),
        ({"path": "/p", "cookies": [{"name": "c", "vaule": "a"}]}, "vaule"),
        ({"path": "/p", "queryStringParameters": {"q": {"parameterStyle": "FORM", "vaules": ["a"]}}}, "vaules"),
    ])
    def test_a_typo_in_a_list_form_entry_is_refused_at_the_typo(self, mockserver_client, http_request, typo):
        with pytest.raises(MockServerServerError) as raised:
            mockserver_client.upsert(Expectation.from_dict({"httpRequest": http_request, "httpResponse": {}}))
        assert raised.value.status == 400
        assert any(str(problem.get("location", "")).endswith(typo) for problem in raised.value.problems)

    def test_a_parameter_style_query_entry_is_kept(self, mockserver_client, mockserver_url):
        host, port = mockserver_url
        mockserver_client.upsert(Expectation.from_dict({
            "httpRequest": {
                "path": "/style",
                "queryStringParameters": {"q": {"parameterStyle": "PIPE_DELIMITED", "values": ["a", "b"]}},
            },
            "httpResponse": {"statusCode": 203},
        }))
        _answer_any_other_request_to(mockserver_client, "/style")
        assert _status(host, port, "/style?q=a%7Cb") == 203
        assert _status(host, port, "/style?q=zzz") == 418
