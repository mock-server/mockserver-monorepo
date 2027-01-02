//! Every case in `test-fixtures/errors`, answered as a 10.x server answers it
//! (JSON, because the client asks for it) and as an older server does (text),
//! reaches the caller as the same error with the server's own words.

use std::path::PathBuf;
use std::sync::mpsc;
use std::thread;

use mockserver_client::{ClientBuilder, Error, HttpRequest, MockServerClient, Problem, VerificationTimes};
use serde_json::Value;

fn fixtures() -> Vec<Value> {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../test-fixtures/errors");
    let mut paths: Vec<PathBuf> = std::fs::read_dir(&dir)
        .expect("read test-fixtures/errors")
        .map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
        .collect();
    paths.sort();
    let fixtures: Vec<Value> = paths
        .iter()
        .map(|path| serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap())
        .collect();
    assert!(!fixtures.is_empty());
    fixtures
}

/// A one-request stub that answers with `status` and `body`, and reports the
/// request's `Accept` header.
fn stub(status: u16, body: String, content_type: &str) -> (MockServerClient, mpsc::Receiver<Option<String>>) {
    let server = tiny_http::Server::http("127.0.0.1:0").expect("bind stub server");
    let port = match server.server_addr() {
        tiny_http::ListenAddr::IP(addr) => addr.port(),
        #[allow(unreachable_patterns)]
        _ => panic!("expected IP listen address"),
    };
    let (tx, rx) = mpsc::channel();
    let content_type = tiny_http::Header::from_bytes("Content-Type", content_type).unwrap();
    thread::spawn(move || {
        let mut request = server.recv().expect("stub recv");
        let accept = request
            .headers()
            .iter()
            .find(|h| h.field.equiv("Accept"))
            .map(|h| h.value.as_str().to_string());
        let mut ignored = Vec::new();
        request.as_reader().read_to_end(&mut ignored).ok();
        tx.send(accept).ok();
        let response = tiny_http::Response::from_string(body)
            .with_status_code(tiny_http::StatusCode(status))
            .with_header(content_type);
        request.respond(response).ok();
    });
    let client = ClientBuilder::new("127.0.0.1", port).build().expect("build client");
    (client, rx)
}

/// The documented operation a fixture exercises: its `operation`, else its
/// method and path without the query.
fn operation(fixture: &Value) -> String {
    if let Some(operation) = fixture["operation"].as_str() {
        return operation.to_string();
    }
    let path = fixture["request"]["path"].as_str().unwrap();
    let path = path.split('?').next().unwrap();
    format!("{} {}", fixture["request"]["method"].as_str().unwrap(), path)
}

fn is_verification(operation: &str) -> bool {
    operation == "PUT /mockserver/verify" || operation == "PUT /mockserver/verifySequence"
}

/// The client call for a fixture. Operations without their own call go
/// through `reset`, which takes every status from 400 up to `Error::Server`.
fn call_for(client: &MockServerClient, operation: &str) -> Error {
    match operation {
        "PUT /mockserver/expectation" => client
            .upsert_raw(serde_json::json!({"httpRequest": {"path": "/orders"}, "httpResponse": {"statusCode": 200}}))
            .map(|_| ())
            .unwrap_err(),
        "PUT /mockserver/verify" => client
            .verify(HttpRequest::new().method("GET").path("/orders"), VerificationTimes::at_least(1))
            .unwrap_err(),
        "PUT /mockserver/verifySequence" => client
            .verify_sequence(vec![HttpRequest::new().path("/login"), HttpRequest::new().path("/orders")])
            .unwrap_err(),
        _ => client.reset().unwrap_err(),
    }
}

fn opt(value: &Value) -> Option<String> {
    value.as_str().map(str::to_string)
}

fn problem_field<'a>(problem: &'a Problem, key: &str) -> &'a Option<String> {
    match key {
        "kind" => &problem.kind,
        "schemaType" => &problem.schema_type,
        "keyword" => &problem.keyword,
        "location" => &problem.location,
        "pointer" => &problem.pointer,
        "message" => &problem.message,
        "hint" => &problem.hint,
        "expected" => &problem.expected,
        "found" => &problem.found,
        other => panic!("the client keeps no problem field {other}"),
    }
}

#[test]
fn each_json_error_carries_the_server_text_and_fields() {
    for fixture in fixtures() {
        let description = fixture["description"].as_str().unwrap().to_string();
        let operation = operation(&fixture);
        let expected = &fixture["response"];
        let json = &expected["json"];
        let status = expected["status"].as_u64().unwrap() as u16;
        let text = json["text"].as_str().unwrap();
        let body = serde_json::to_string(json).unwrap();
        let (client, rx) = stub(status, body.clone(), "application/json; charset=utf-8");

        let error = call_for(&client, &operation);

        assert_eq!(rx.recv().unwrap().as_deref(), Some("application/json"), "{description}");
        assert_eq!(error.to_string(), text, "{description}");
        if status == 406 && is_verification(&operation) {
            assert!(matches!(error, Error::VerificationFailure(_)), "{description}: {error:?}");
            continue;
        }
        let server = error.server_error().unwrap_or_else(|| panic!("{description}: {error:?}"));
        assert_eq!(server.status, status, "{description}");
        assert_eq!(server.message(), text, "{description}");
        assert_eq!(server.kind, opt(&json["kind"]), "{description}");
        assert_eq!(server.fix, opt(&json["fix"]), "{description}");
        assert_eq!(server.body, body, "{description}");
        assert_eq!(&serde_json::from_str::<Value>(&server.body).unwrap(), json, "{description}");
        let problems = json["problems"].as_array().cloned().unwrap_or_default();
        assert_eq!(server.problems.len(), problems.len(), "{description}");
        for (actual, wanted) in server.problems.iter().zip(problems.iter()) {
            for (key, value) in wanted.as_object().unwrap() {
                assert_eq!(problem_field(actual, key), &opt(value), "{description}: problem {key}");
            }
        }
    }
}

#[test]
fn each_text_error_from_an_older_server_is_used_as_sent() {
    for fixture in fixtures() {
        let description = fixture["description"].as_str().unwrap().to_string();
        let operation = operation(&fixture);
        let expected = &fixture["response"];
        let status = expected["status"].as_u64().unwrap() as u16;
        let text = expected["text"].as_str().unwrap().to_string();
        let content_type = expected["contentTypeWithoutAccept"].as_str().unwrap();
        let (client, _rx) = stub(status, text.clone(), content_type);

        let error = call_for(&client, &operation);

        assert_eq!(error.to_string(), text, "{description}");
        if status == 406 && is_verification(&operation) {
            assert!(matches!(error, Error::VerificationFailure(_)), "{description}: {error:?}");
            continue;
        }
        let server = error.server_error().unwrap_or_else(|| panic!("{description}: {error:?}"));
        assert_eq!(server.status, status, "{description}");
        assert_eq!(server.kind, None, "{description}");
        assert!(server.problems.is_empty(), "{description}");
        assert_eq!(server.fix, None, "{description}");
        assert_eq!(server.body, text, "{description}");
    }
}

#[test]
fn an_older_servers_json_error_field_is_the_message() {
    let (client, _rx) = stub(403, r#"{"error":"load generation not enabled"}"#.to_string(), "application/json");

    let error = client.start_load_scenarios(&["smoke"]).unwrap_err();

    let server = error.server_error().expect("a server error");
    assert_eq!(error.to_string(), "load generation not enabled");
    assert_eq!(server.status, 403);
    assert_eq!(server.kind, None);
}

#[test]
fn an_error_with_no_body_names_the_status() {
    let (client, _rx) = stub(404, String::new(), "text/plain");

    let error = client
        .verify(HttpRequest::new().path("/orders"), VerificationTimes::at_least(1))
        .unwrap_err();

    assert_eq!(error.to_string(), "HTTP 404");
    assert_eq!(error.server_error().map(|e| e.status), Some(404));
}

#[test]
fn a_connection_failure_is_a_transport_error_not_a_server_error() {
    let port = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port();
    let client = ClientBuilder::new("127.0.0.1", port).build().unwrap();

    let error = client
        .verify(HttpRequest::new().path("/orders"), VerificationTimes::at_least(1))
        .unwrap_err();

    assert!(matches!(error, Error::Transport(_)), "{error:?}");
}

#[test]
fn an_error_body_longer_than_the_cap_is_cut_and_marked() {
    use mockserver_client::{ServerError, MAX_ERROR_BODY};
    let cut = format!("{}\n[truncated by the client]", "x".repeat(MAX_ERROR_BODY));

    let long = ServerError::from_response(500, "x".repeat(MAX_ERROR_BODY + 10));
    let exact = ServerError::from_response(500, "x".repeat(MAX_ERROR_BODY));

    assert_eq!(long.message(), cut);
    assert_eq!(long.body, cut);
    assert_eq!(exact.message(), "x".repeat(MAX_ERROR_BODY));
    assert_eq!(exact.body, "x".repeat(MAX_ERROR_BODY));
}

#[test]
fn an_error_body_is_cut_on_a_character_boundary() {
    use mockserver_client::{ServerError, MAX_ERROR_BODY};
    let body = format!("{}é{}", "x".repeat(MAX_ERROR_BODY - 1), "x".repeat(10));

    let error = ServerError::from_response(500, body);

    assert_eq!(error.body, format!("{}\n[truncated by the client]", "x".repeat(MAX_ERROR_BODY - 1)));
}
