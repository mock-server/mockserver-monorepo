"""Live TLS tests for the HTTP control plane against a real MockServer.

``MOCKSERVER_TLS_URL`` names a MockServer whose CA is ``test-fixtures/tls/ca.pem``;
``MOCKSERVER_MTLS_URL`` names one that also requires a client certificate signed by that
CA. See ``test-fixtures/tls/README.md`` for how to start both.
"""

import os
import urllib.parse
import uuid
from pathlib import Path

import pytest

from mockserver import (
    Expectation,
    HttpRequest,
    HttpResponse,
    MockServerClient,
    MockServerConnectionError,
)

pytestmark = pytest.mark.integration

FIXTURES = Path(__file__).resolve().parents[2] / "test-fixtures" / "tls"
CA = str(FIXTURES / "ca.pem")
OTHER_CA = str(FIXTURES / "other-ca.pem")
CLIENT_CERT = str(FIXTURES / "leaf-cert.pem")
CLIENT_KEY = str(FIXTURES / "leaf-key.pem")


def _server(env_name):
    url = os.environ.get(env_name)
    if not url:
        if os.environ.get("MOCKSERVER_REQUIRE_SERVER") == "true":
            pytest.fail(f"{env_name} is not set but MOCKSERVER_REQUIRE_SERVER=true")
        pytest.skip(f"{env_name} is not set")
    parsed = urllib.parse.urlparse(url)
    return parsed.hostname, parsed.port


@pytest.fixture()
def tls_server():
    return _server("MOCKSERVER_TLS_URL")


@pytest.fixture()
def mtls_server():
    return _server("MOCKSERVER_MTLS_URL")


def _round_trip(client):
    path = f"/tls-live-{uuid.uuid4()}"
    client.upsert(
        Expectation(
            http_request=HttpRequest(path=path),
            http_response=HttpResponse(status_code=200),
        )
    )
    active = client.retrieve_active_expectations(HttpRequest(path=path))
    assert len(active) == 1
    client.clear(HttpRequest(path=path))


class TestHttpsWithTrustedCa:
    def test_succeeds_with_mockserver_ca(self, tls_server):
        host, port = tls_server
        with MockServerClient(host, port, secure=True, ca_cert_path=CA) as client:
            _round_trip(client)

    def test_rejects_server_not_signed_by_configured_ca(self, tls_server):
        host, port = tls_server
        with MockServerClient(host, port, secure=True, ca_cert_path=OTHER_CA) as client:
            with pytest.raises(MockServerConnectionError, match="CERTIFICATE_VERIFY_FAILED"):
                client.reset()

    def test_rejects_untrusted_server_by_default(self, tls_server):
        host, port = tls_server
        with MockServerClient(host, port, secure=True) as client:
            with pytest.raises(MockServerConnectionError, match="CERTIFICATE_VERIFY_FAILED"):
                client.reset()


class TestInsecure:
    def test_tls_verify_false_accepts_untrusted_server(self, tls_server):
        host, port = tls_server
        with MockServerClient(host, port, secure=True, tls_verify=False) as client:
            _round_trip(client)


class TestMutualTls:
    def test_succeeds_with_client_certificate(self, mtls_server):
        host, port = mtls_server
        with MockServerClient(
            host,
            port,
            secure=True,
            ca_cert_path=CA,
            client_cert_path=CLIENT_CERT,
            client_key_path=CLIENT_KEY,
        ) as client:
            _round_trip(client)

    def test_fails_without_client_certificate(self, mtls_server):
        host, port = mtls_server
        with MockServerClient(host, port, secure=True, ca_cert_path=CA) as client:
            with pytest.raises(MockServerConnectionError):
                client.reset()
