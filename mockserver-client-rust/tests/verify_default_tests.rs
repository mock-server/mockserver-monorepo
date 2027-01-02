//! Wire tests for the times each verify entry point sends, using a one-shot
//! `tiny_http` stub (no running MockServer required). With no times, `times`
//! is left out so the server's default (at least once) applies.

use std::sync::mpsc;
use std::thread;

use mockserver_client::*;

/// Start a one-shot stub that answers 202 and yields the JSON body it received.
fn stub() -> (MockServerClient, mpsc::Receiver<serde_json::Value>) {
    let server = tiny_http::Server::http("127.0.0.1:0").expect("bind stub server");
    let port = match server.server_addr() {
        tiny_http::ListenAddr::IP(addr) => addr.port(),
        #[allow(unreachable_patterns)]
        _ => panic!("expected IP listen address"),
    };
    let (tx, rx) = mpsc::channel();
    thread::spawn(move || {
        let mut request = server.recv().expect("stub recv");
        let mut body = Vec::new();
        request.as_reader().read_to_end(&mut body).ok();
        tx.send(serde_json::from_slice(&body).expect("request body is JSON"))
            .ok();
        request
            .respond(tiny_http::Response::from_string("").with_status_code(202))
            .ok();
    });
    let client = ClientBuilder::new("127.0.0.1", port)
        .build()
        .expect("build client");
    (client, rx)
}

fn verification(times: Option<VerificationTimes>) -> Verification {
    Verification {
        http_request: Some(HttpRequest::new().path("/a")),
        http_response: None,
        times,
        maximum_number_of_request_to_return_in_verification_failure: None,
        extra: Extra::new(),
    }
}

#[test]
fn verify_raw_without_times_leaves_times_to_the_server() {
    let (client, rx) = stub();
    client.verify_raw(&verification(None)).expect("verify_raw");
    let sent = rx.recv().expect("captured body");
    assert!(sent.get("times").is_none(), "times should be left out: {sent}");
}

#[test]
fn verify_raw_with_explicit_once_is_unchanged() {
    let (client, rx) = stub();
    client
        .verify_raw(&verification(Some(VerificationTimes::exactly(1))))
        .expect("verify_raw");
    let sent = rx.recv().expect("captured body");
    assert_eq!(sent["times"], serde_json::json!({"atLeast": 1, "atMost": 1}));
}

#[test]
fn verify_sends_the_given_times() {
    let (client, rx) = stub();
    client
        .verify(HttpRequest::new().path("/a"), VerificationTimes::at_least(2))
        .expect("verify");
    let sent = rx.recv().expect("captured body");
    assert_eq!(sent["times"], serde_json::json!({"atLeast": 2}));
}
