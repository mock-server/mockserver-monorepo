//! `keyMatchStyle` inside the object form of headers, query-string parameters
//! and path parameters. No running MockServer is required.

use mockserver_client::*;
use serde_json::{json, Value};

/// The shape a MockServer returns from retrieveActiveExpectations when a
/// matcher uses keyMatchStyle: a string entry beside the name -> [values] ones.
fn retrieved_list() -> Value {
    json!([
        {
            "httpRequest": {
                "path": "/k/{id}",
                "pathParameters": { "keyMatchStyle": "MATCHING_KEY", "id": ["[0-9]+"] },
                "queryStringParameters": { "keyMatchStyle": "MATCHING_KEY", "q": ["1"] },
                "headers": { "keyMatchStyle": "MATCHING_KEY", "X-A": ["b"] }
            },
            "httpResponse": { "body": "ok" }
        },
        { "httpRequest": { "path": "/plain" }, "httpResponse": { "body": "plain" } }
    ])
}

#[test]
fn a_key_match_style_expectation_does_not_fail_the_retrieved_list() {
    let list: Vec<Expectation> = serde_json::from_value(retrieved_list())
        .expect("one keyMatchStyle expectation must not fail the whole list");
    assert_eq!(list.len(), 2);

    let req = list[0].http_request.as_ref().unwrap();
    assert_eq!(req.header_key_match_style, Some(KeyMatchStyle::MatchingKey));
    assert_eq!(
        req.query_string_parameter_key_match_style,
        Some(KeyMatchStyle::MatchingKey)
    );
    assert_eq!(req.path_parameter_key_match_style, Some(KeyMatchStyle::MatchingKey));

    let headers = req.headers.as_ref().unwrap();
    assert!(!headers.contains_key("keyMatchStyle"), "read as a header name: {headers:?}");
    assert_eq!(headers.get("X-A"), Some(&vec!["b".to_string()]));
    let query = req.query_string_parameters.as_ref().unwrap();
    assert!(!query.contains_key("keyMatchStyle"), "read as a query name: {query:?}");
    let path = req.path_parameters.as_ref().unwrap();
    assert!(!path.contains_key("keyMatchStyle"), "read as a path parameter name: {path:?}");
}

#[test]
fn a_retrieved_key_match_style_re_sends_as_a_string() {
    let list: Vec<Expectation> = serde_json::from_value(retrieved_list()).unwrap();
    let out = serde_json::to_value(list[0].http_request.as_ref().unwrap()).unwrap();
    for field in ["headers", "queryStringParameters", "pathParameters"] {
        assert_eq!(out[field]["keyMatchStyle"], json!("MATCHING_KEY"), "{field}: {out}");
    }
    assert_eq!(out["headers"]["X-A"], json!(["b"]));
    assert_eq!(out["pathParameters"]["id"], json!(["[0-9]+"]));
}

#[test]
fn the_builders_send_the_style_beside_the_entries() {
    let req = HttpRequest::new()
        .path("/k/{id}")
        .header("X-A", "b")
        .header_key_match_style(KeyMatchStyle::MatchingKey)
        .query_param_matcher("q", MatcherValue::literal("!1"))
        .query_param_key_match_style(KeyMatchStyle::SubSet)
        .path_param_key_match_style(KeyMatchStyle::MatchingKey);
    let out = serde_json::to_value(&req).unwrap();

    assert_eq!(out["headers"], json!({ "X-A": ["b"], "keyMatchStyle": "MATCHING_KEY" }));
    assert_eq!(out["queryStringParameters"]["keyMatchStyle"], json!("SUB_SET"));
    assert!(out["queryStringParameters"]["q"][0].is_object(), "{out}");
    // a style with no entries is still sent, as the schema allows, and reads back the same
    assert_eq!(out["pathParameters"], json!({ "keyMatchStyle": "MATCHING_KEY" }));
    let back: HttpRequest = serde_json::from_value(out.clone()).unwrap();
    assert_eq!(serde_json::to_value(&back).unwrap(), out);
}

#[test]
fn no_style_leaves_the_wire_unchanged() {
    let req = HttpRequest::new().path("/p").header("X-A", "b").query_param("q", "1");
    let out = serde_json::to_value(&req).unwrap();
    assert_eq!(out, json!({ "path": "/p", "headers": { "X-A": ["b"] }, "queryStringParameters": { "q": ["1"] } }));
}

#[test]
fn an_unknown_style_reads_as_unknown_rather_than_failing() {
    let req: HttpRequest = serde_json::from_value(json!({
        "headers": { "keyMatchStyle": "A_VALUE_FROM_A_NEWER_SERVER", "X-A": ["b"] }
    }))
    .unwrap();
    assert_eq!(req.header_key_match_style, Some(KeyMatchStyle::Unknown));
}
