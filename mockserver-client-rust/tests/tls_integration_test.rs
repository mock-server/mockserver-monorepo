//! Live TLS tests for the HTTP control plane against a real MockServer.
//!
//! `MOCKSERVER_TLS_URL` names a MockServer whose CA is `test-fixtures/tls/ca.pem`;
//! `MOCKSERVER_MTLS_URL` names one that also requires a client certificate signed by
//! that CA. See `test-fixtures/tls/README.md` for how to start both. Like
//! `integration_test.rs`, the tests are `#[ignore]` and panic when the URL is unset:
//!
//! ```sh
//! MOCKSERVER_TLS_URL=https://localhost:18443 MOCKSERVER_MTLS_URL=https://localhost:18444 \
//!   cargo test --test tls_integration_test -- --ignored
//! ```

use mockserver_client::*;
use std::path::PathBuf;

fn fixture(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("..")
        .join("test-fixtures")
        .join("tls")
        .join(name)
}

fn server(env_name: &str) -> ClientBuilder {
    let url = std::env::var(env_name).unwrap_or_else(|_| panic!("{env_name} must be set (e.g., https://localhost:18443)"));
    let without_scheme = url
        .trim_end_matches('/')
        .strip_prefix("https://")
        .unwrap_or_else(|| panic!("{env_name} must be an https:// URL"));
    let (host, port) = without_scheme
        .rsplit_once(':')
        .unwrap_or_else(|| panic!("{env_name} must include a port"));
    ClientBuilder::new(host, port.parse().expect("port must be a valid u16")).secure(true)
}

fn round_trip(client: &MockServerClient, path: &str) {
    client
        .when(HttpRequest::new().path(path))
        .respond(HttpResponse::new().status_code(200))
        .expect("creating an expectation over TLS failed");
    let active = client
        .retrieve_active_expectations(Some(&HttpRequest::new().path(path)))
        .expect("retrieving expectations over TLS failed");
    assert_eq!(active.len(), 1, "one active expectation for {path}");
    client
        .clear(Some(&HttpRequest::new().path(path)), Some(ClearType::All))
        .expect("clearing over TLS failed");
}

/// The error and every source beneath it, lower-cased: reqwest reports a TLS failure in a source.
fn error_chain(error: &Error) -> String {
    let mut text = error.to_string();
    let mut source = std::error::Error::source(error);
    while let Some(cause) = source {
        text.push_str(" | ");
        text.push_str(&cause.to_string());
        source = cause.source();
    }
    text.to_lowercase()
}

/// Asserts the request fails in the TLS layer, with an error that mentions one of `wanted`.
fn expect_tls_failure(client: &MockServerClient, wanted: &[&str]) {
    let error = client.reset().expect_err("the TLS handshake must fail");
    assert!(matches!(error, Error::Transport(_)), "want a transport error, got {error:?}");
    let chain = error_chain(&error);
    assert!(wanted.iter().any(|w| chain.contains(w)), "want one of {wanted:?} in: {chain}");
}

#[test]
#[ignore]
fn https_with_trusted_ca_succeeds() {
    let client = server("MOCKSERVER_TLS_URL")
        .ca_cert_pem_path(fixture("ca.pem"))
        .build()
        .expect("build client");
    round_trip(&client, "/tls-live-trusted-ca");
}

#[test]
#[ignore]
fn https_rejects_server_not_signed_by_configured_ca() {
    let client = server("MOCKSERVER_TLS_URL")
        .ca_cert_pem_path(fixture("other-ca.pem"))
        .build()
        .expect("build client");
    expect_tls_failure(&client, &["certificate", "trust"]);
}

#[test]
#[ignore]
fn https_rejects_untrusted_server_by_default() {
    let client = server("MOCKSERVER_TLS_URL").build().expect("build client");
    expect_tls_failure(&client, &["certificate", "trust"]);
}

#[test]
#[ignore]
fn tls_verify_false_accepts_untrusted_server() {
    let client = server("MOCKSERVER_TLS_URL")
        .tls_verify(false)
        .build()
        .expect("build client");
    round_trip(&client, "/tls-live-insecure");
}

#[test]
#[ignore]
fn mtls_with_client_certificate_succeeds() {
    let client = server("MOCKSERVER_MTLS_URL")
        .ca_cert_pem_path(fixture("ca.pem"))
        .client_cert_pem(fixture("leaf-cert.pem"), fixture("leaf-key.pem"))
        .build()
        .expect("build client");
    round_trip(&client, "/tls-live-mtls");
}

#[test]
#[ignore]
fn mtls_fails_without_client_certificate() {
    let client = server("MOCKSERVER_MTLS_URL")
        .ca_cert_pem_path(fixture("ca.pem"))
        .build()
        .expect("build client");
    expect_tls_failure(&client, &["certificate required", "alert", "handshake"]);
}
