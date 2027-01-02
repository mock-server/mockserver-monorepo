//! Fields the typed model does not name survive a read-then-write, so MockServer
//! can name a mistyped field instead of it vanishing. Covers every expectation in
//! repo-root `test-fixtures/unknown-fields/` (see its README) and the rule that a
//! key set both as a typed field and in `extra` is sent once, with the typed value.

use mockserver_client::*;
use serde::de::{Deserialize, Deserializer, MapAccess, SeqAccess, Visitor};
use serde_json::{json, Value};
use std::path::PathBuf;

/// JSON as written: object keys in order, and a duplicate key is an error.
#[derive(Debug, PartialEq)]
enum Ordered {
    Scalar(Value),
    Array(Vec<Ordered>),
    Object(Vec<(String, Ordered)>),
}

impl<'de> Deserialize<'de> for Ordered {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        struct OrderedVisitor;

        impl<'de> Visitor<'de> for OrderedVisitor {
            type Value = Ordered;

            fn expecting(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
                f.write_str("any JSON value")
            }

            fn visit_bool<E>(self, v: bool) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::from(v)))
            }

            fn visit_i64<E>(self, v: i64) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::from(v)))
            }

            fn visit_u64<E>(self, v: u64) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::from(v)))
            }

            fn visit_f64<E>(self, v: f64) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::from(v)))
            }

            fn visit_str<E>(self, v: &str) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::from(v)))
            }

            fn visit_unit<E>(self) -> std::result::Result<Ordered, E> {
                Ok(Ordered::Scalar(Value::Null))
            }

            fn visit_seq<A: SeqAccess<'de>>(
                self,
                mut seq: A,
            ) -> std::result::Result<Ordered, A::Error> {
                let mut items = Vec::new();
                while let Some(item) = seq.next_element()? {
                    items.push(item);
                }
                Ok(Ordered::Array(items))
            }

            fn visit_map<A: MapAccess<'de>>(
                self,
                mut map: A,
            ) -> std::result::Result<Ordered, A::Error> {
                let mut entries: Vec<(String, Ordered)> = Vec::new();
                while let Some((key, value)) = map.next_entry::<String, Ordered>()? {
                    if entries.iter().any(|(k, _)| *k == key) {
                        return Err(serde::de::Error::custom(format!("duplicate key {key:?}")));
                    }
                    entries.push((key, value));
                }
                Ok(Ordered::Object(entries))
            }
        }

        deserializer.deserialize_any(OrderedVisitor)
    }
}

impl Ordered {
    fn at(&self, pointer: &str) -> &Ordered {
        pointer
            .split('/')
            .skip(1)
            .fold(self, |node, token| match node {
                Ordered::Object(entries) => {
                    &entries
                        .iter()
                        .find(|(k, _)| k == token)
                        .unwrap_or_else(|| panic!("no {token} in {pointer}"))
                        .1
                }
                Ordered::Array(items) => &items[token.parse::<usize>().unwrap()],
                Ordered::Scalar(_) => panic!("{pointer} goes through a scalar"),
            })
    }

    fn keys(&self) -> Vec<&str> {
        match self {
            Ordered::Object(entries) => entries.iter().map(|(k, _)| k.as_str()).collect(),
            _ => panic!("not an object"),
        }
    }
}

fn fixture_dir() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../test-fixtures/unknown-fields")
}

/// Every expectation fixture as `(file name, text)`.
fn fixtures() -> Vec<(String, String)> {
    let mut paths: Vec<PathBuf> = std::fs::read_dir(fixture_dir())
        .expect("read test-fixtures/unknown-fields")
        .map(|entry| entry.unwrap().path())
        .filter(|p| p.extension().is_some_and(|e| e == "json"))
        .filter(|p| p.file_name().unwrap() != "expected-problems.json")
        .collect();
    paths.sort();
    assert!(
        paths.len() >= 5,
        "expected the unknown-field fixtures, found {paths:?}"
    );
    paths
        .iter()
        .map(|p| {
            (
                p.file_name().unwrap().to_string_lossy().into_owned(),
                std::fs::read_to_string(p).unwrap(),
            )
        })
        .collect()
}

/// The pointers MockServer reports for each fixture: the unknown keys.
fn expected_problems() -> serde_json::Map<String, Value> {
    let text = std::fs::read_to_string(fixture_dir().join("expected-problems.json")).unwrap();
    serde_json::from_str(&text).unwrap()
}

fn round_trip(text: &str) -> String {
    let expectation: Expectation = serde_json::from_str(text).unwrap();
    serde_json::to_string(&expectation).unwrap()
}

#[test]
fn every_fixture_is_sent_back_as_read_with_no_key_lost_added_or_repeated() {
    for (name, text) in fixtures() {
        let sent = round_trip(&text);
        serde_json::from_str::<Ordered>(&sent).unwrap_or_else(|e| panic!("{name}: {e} in {sent}"));
        let read: Value = serde_json::from_str(&text).unwrap();
        let written: Value = serde_json::from_str(&sent).unwrap();
        assert_eq!(written, read, "{name}");
    }
}

/// Known fields come first in the model's order; the unknown keys of an object
/// follow them, sorted (serde_json's map is sorted without `preserve_order`).
#[test]
fn unknown_keys_follow_the_known_fields_of_their_object_sorted() {
    let problems = expected_problems();
    for (name, text) in fixtures() {
        let sent: Ordered = serde_json::from_str(&round_trip(&text)).unwrap();
        let mut by_parent: Vec<(String, Vec<String>)> = Vec::new();
        for pointer in problems[&name].as_array().unwrap() {
            let (parent, key) = pointer.as_str().unwrap().rsplit_once('/').unwrap();
            match by_parent.iter_mut().find(|(p, _)| p == parent) {
                Some((_, keys)) => keys.push(key.to_string()),
                None => by_parent.push((parent.to_string(), vec![key.to_string()])),
            }
        }
        for (parent, mut unknown) in by_parent {
            unknown.sort();
            let keys = sent.at(&parent).keys();
            let tail = &keys[keys.len() - unknown.len()..];
            assert_eq!(tail, unknown, "{name}: keys of {parent:?} are {keys:?}");
        }
    }
    let sent: Ordered = serde_json::from_str(&round_trip(&fixture("field_order.json"))).unwrap();
    assert_eq!(
        sent.keys(),
        ["httpRequest", "httpResponse", "alpha", "mike", "zulu"]
    );
    assert_eq!(
        sent.at("/httpRequest").keys(),
        ["path", "bravo", "xray", "yankee"]
    );
}

fn fixture(name: &str) -> String {
    fixtures().into_iter().find(|(n, _)| n == name).unwrap().1
}

/// Integers a u64 or an i64 holds keep their text. A double keeps its value but
/// is written in serde_json's form (`1.5e300` goes out as `1.5e+300`). An integer
/// past the 64-bit range and a 34-digit decimal are read as a double, so they are
/// sent as that double: serde_json keeps them only with `arbitrary_precision`.
#[test]
fn numbers_keep_their_text_where_serde_json_can_hold_them() {
    let sent = round_trip(&fixture("numbers.json"));
    for kept in [
        "\"maxSafePlusOne\":9007199254740993",
        "\"u64Max\":18446744073709551615",
        "\"i64Min\":-9223372036854775808",
        "\"exponent\":1.5e+300",
    ] {
        assert!(sent.contains(kept), "{kept} not in {sent}");
    }
    assert!(
        sent.contains("\"beyondU64\":1.2345678901234568e+29"),
        "{sent}"
    );
    assert!(sent.contains("\"longDecimal\":0.1"), "{sent}");
}

fn sent_once(value: &impl serde::Serialize) -> Value {
    let text = serde_json::to_string(value).unwrap();
    serde_json::from_str::<Ordered>(&text).unwrap_or_else(|e| panic!("{e} in {text}"));
    let via_value = serde_json::to_value(value).unwrap();
    let parsed: Value = serde_json::from_str(&text).unwrap();
    assert_eq!(via_value, parsed, "to_value and to_string must agree");
    parsed
}

fn extra(entries: Value) -> Extra {
    entries.as_object().unwrap().clone()
}

#[test]
fn a_key_both_typed_and_in_extra_is_sent_once_with_the_typed_value() {
    let mut expectation = Expectation::new(HttpRequest::new().path("/typed")).id("typed-id");
    expectation.extra = extra(json!({ "id": "extra-id", "httpRequest": {}, "other": 1 }));
    let sent = sent_once(&expectation);
    assert_eq!(sent["id"], "typed-id");
    assert_eq!(sent["httpRequest"], json!({ "path": "/typed" }));
    assert_eq!(sent["other"], 1);

    let mut request = HttpRequest::new().path("/typed");
    request.extra = extra(json!({ "path": "/extra", "method": "PUT" }));
    let sent = sent_once(&request);
    assert_eq!(sent, json!({ "path": "/typed", "method": "PUT" }));

    let mut response = HttpResponse::new().status_code(201).body("typed");
    response.extra = extra(json!({ "statusCode": 500, "body": { "type": "JSON", "json": "{}" } }));
    assert_eq!(
        sent_once(&response),
        json!({ "statusCode": 201, "body": "typed" })
    );

    let mut times = Times::exactly(2);
    times.extra = extra(json!({ "remainingTimes": 9, "timesExtra": true }));
    assert_eq!(
        sent_once(&times),
        json!({ "remainingTimes": 2, "unlimited": false, "timesExtra": true })
    );

    let mut matcher = MatcherValue::literal("typed");
    matcher.extra = extra(json!({ "value": "extra", "not": true }));
    assert_eq!(
        sent_once(&matcher),
        json!({ "not": false, "value": "typed" })
    );

    let mut load_step = LoadStep::new(HttpRequest::new().path("/load"));
    load_step.extra = extra(json!({ "request": { "path": "/extra" }, "stepExtra": 1 }));
    let sent = sent_once(&load_step);
    assert_eq!(sent["request"], json!({ "path": "/load" }));
    assert_eq!(sent["stepExtra"], 1);
}

#[test]
fn a_key_only_in_extra_is_sent_from_extra() {
    let mut delay = Delay::milliseconds(5);
    delay.extra = extra(json!({ "delayExtra": [1, 2] }));
    assert_eq!(
        sent_once(&delay),
        json!({ "timeUnit": "MILLISECONDS", "value": 5, "delayExtra": [1, 2] })
    );

    let mut response = HttpResponse::new().status_code(200);
    response.extra = extra(json!({ "body": { "type": "JSON", "json": "{}" } }));
    assert_eq!(
        sent_once(&response)["body"],
        json!({ "type": "JSON", "json": "{}" })
    );
}

#[test]
fn template_parameters_and_a_repeated_typed_key_are_each_sent_once() {
    let mut parameters = serde_json::Map::new();
    parameters.insert("greeting".into(), json!("hi"));
    let mut expectation = Expectation::new(HttpRequest::new().path("/t"))
        .priority(4)
        .respond_template_with_parameters(HttpTemplate::new("VELOCITY", "x"), parameters);
    expectation.extra.insert("priority".into(), json!(99));
    let sent = sent_once(&expectation);
    assert_eq!(sent["priority"], 4);
    assert_eq!(
        sent["httpResponseTemplate"]["parameters"],
        json!({ "greeting": "hi" })
    );
    assert!(sent.get("httpResponseTemplate.parameters").is_none());
}

#[test]
fn an_unknown_field_in_a_matcher_object_keeps_the_object_form() {
    let request: HttpRequest = serde_json::from_value(json!({
        "headers": { "X-A": [{ "value": "a", "valueExtra": 1 }], "X-B": ["b"] }
    }))
    .unwrap();
    let sent = sent_once(&request);
    assert_eq!(
        sent["headers"]["X-A"],
        json!([{ "value": "a", "valueExtra": 1 }])
    );
    assert_eq!(sent["headers"]["X-B"], json!(["b"]));
}

/// Each matcher form MockServer accepts for a header, query-string parameter,
/// cookie or path parameter is sent back as it came, so none is loosened.
#[test]
fn every_matcher_form_is_sent_back_as_it_came() {
    let schema = json!({ "type": "string", "pattern": "^a$" });
    let forms = [
        json!({ "headers": { "X": [{ "schema": schema }] } }),
        json!({ "headers": { "X": [{ "not": true, "schema": schema }] } }),
        json!({ "headers": { "X": [{ "optional": true, "schema": schema }] } }),
        json!({ "headers": { "X": [{ "vaule": "a" }] } }),
        json!({ "headers": { "X": [{ "after": "now -1 hours", "zone": "UTC" }] } }),
        json!({ "headers": { "X": [{ "after": "now -1 hours", "dateExtra": 1 }] } }),
        json!({ "headers": { "X": "a", "Y": ["b"] } }),
        json!({ "queryStringParameters": { "q": [{ "schema": schema }] } }),
        json!({ "queryStringParameters": { "q": { "parameterStyle": "FORM_EXPLODED", "values": ["a"] } } }),
        json!({ "queryStringParameters": {
            "keyMatchStyle": "MATCHING_KEY",
            "q": { "parameterStyle": "FORM", "values": [{ "schema": schema }] },
            "r": ["x"]
        } }),
        json!({ "cookies": { "c": { "schema": schema } } }),
        json!({ "cookies": { "c": { "not": true, "value": "a", "cookieExtra": true } } }),
        json!({ "pathParameters": { "p": [{ "schema": schema }] } }),
        json!({ "pathParameters": { "p": { "parameterStyle": "LABEL", "values": ["a"] } } }),
    ];
    for form in forms {
        let request: HttpRequest =
            serde_json::from_value(form.clone()).unwrap_or_else(|e| panic!("{form}: {e}"));
        assert_eq!(sent_once(&request), form);
    }
}

#[test]
fn defaults_in_a_matcher_object_with_other_fields_are_left_out_as_mockserver_writes_it() {
    let request: HttpRequest = serde_json::from_value(json!({
        "headers": { "X": [{ "not": false, "value": "", "schema": { "type": "string" } }] }
    }))
    .unwrap();
    assert_eq!(
        sent_once(&request),
        json!({ "headers": { "X": [{ "schema": { "type": "string" } }] } })
    );
}

/// Each request field in a form its typed field cannot hold is sent back as it
/// came, never as no matcher (which matches anything) or a looser one.
#[test]
fn every_request_field_form_is_sent_back_as_it_came() {
    let schema = json!({ "type": "string", "pattern": "^/a$" });
    let forms = [
        json!({ "path": { "not": true, "value": "/x" } }),
        json!({ "path": { "schema": schema } }),
        json!({ "path": { "not": false, "value": "!x" } }),
        json!({ "method": { "not": true, "value": "GET" } }),
        json!({ "method": { "schema": { "type": "string", "enum": ["GET"] } } }),
        json!({ "headers": [{ "name": "X", "values": ["a"] }] }),
        json!({ "headers": { "X": [{ "not": true }] } }),
        json!({ "queryStringParameters": [{ "name": "q", "values": [{ "schema": schema }] }] }),
        json!({ "pathParameters": [{ "name": "p", "values": ["a"] }] }),
        json!({ "cookies": [{ "name": "c", "value": "a" }] }),
        json!({ "body": { "type": "FILE", "filePath": "/f", "not": true } }),
        json!({ "body": { "type": "FILE", "filePath": "/f", "templatedFilePath": false } }),
        json!({ "body": { "type": "ALL_OF", "not": true, "bodyAllOf": [{ "type": "STRING", "string": "a" }] } }),
        json!({ "body": { "type": "ALL_OF", "optional": true, "bodyAllOf": [] } }),
        json!({ "jwt": { "claims": { "sub": { "schema": schema } }, "issuer": { "not": true, "value": "i" } } }),
        json!({ "socketAddress": { "host": "h", "scheme": "HTTPS" } }),
        json!({ "not": "true" }),
        json!({ "secure": 1 }),
        json!({ "protocol": { "not": true, "value": "HTTP_2" } }),
        json!({ "if": { "path": { "not": true, "value": "/x" } }, "then": { "method": { "schema": schema } } }),
        json!({ "if": { "path": "/a" }, "else": "not a request" }),
        json!({ "operationId": { "value": "op" }, "contextPathPrefix": 1 }),
        json!({ "clientIp": { "not": true, "value": "10.0.0.1" }, "respondBeforeBody": true }),
    ];
    for form in forms {
        let request: HttpRequest =
            serde_json::from_value(form.clone()).unwrap_or_else(|e| panic!("{form}: {e}"));
        assert_eq!(sent_once(&request), form);
    }
}

#[test]
fn a_typed_path_or_method_set_later_replaces_the_one_kept() {
    let request: HttpRequest = serde_json::from_value(json!({
        "method": { "not": true, "value": "GET" },
        "path": { "schema": { "type": "string" } }
    }))
    .unwrap();
    assert_eq!(request.path, None);
    assert_eq!(
        request.extra["path"],
        json!({ "schema": { "type": "string" } })
    );
    let request = request.path("/typed").method("POST");
    assert_eq!(
        sent_once(&request),
        json!({ "method": "POST", "path": "/typed" })
    );
}

#[test]
fn a_kept_path_is_cleared_only_by_removing_it_from_extra() {
    let mut request: HttpRequest = serde_json::from_value(json!({
        "method": "GET",
        "path": { "not": true, "value": "/x" }
    }))
    .unwrap();
    request.path = None;
    assert_eq!(
        sent_once(&request),
        json!({ "method": "GET", "path": { "not": true, "value": "/x" } })
    );
    request.extra.remove("path");
    assert_eq!(sent_once(&request), json!({ "method": "GET" }));
}

#[test]
fn a_nested_request_keeps_its_object_path_inside_an_expectation() {
    let input = json!({
        "httpRequest": { "if": { "path": { "not": true, "value": "/x" } } },
        "httpResponse": { "statusCode": 200 }
    });
    let expectation: Expectation = serde_json::from_value(input.clone()).unwrap();
    assert_eq!(sent_once(&expectation)["httpRequest"], input["httpRequest"]);
}

#[test]
fn a_kept_query_parameter_gives_way_to_a_typed_one_of_the_same_name() {
    let mut request: HttpRequest = serde_json::from_value(json!({
        "queryStringParameters": { "q": { "parameterStyle": "FORM", "values": ["a"] } }
    }))
    .unwrap();
    assert!(request.query_string_parameters.is_none());
    assert!(request.extra.contains_key("queryStringParameters.q"));
    assert_eq!(
        sent_once(&request),
        json!({
            "queryStringParameters": { "q": { "parameterStyle": "FORM", "values": ["a"] } }
        })
    );
    request = request.query_param("q", "typed").query_param("r", "other");
    let sent = sent_once(&request);
    assert_eq!(sent["queryStringParameters"]["q"], json!(["typed"]));
    assert_eq!(sent["queryStringParameters"]["r"], json!(["other"]));
    assert!(sent.get("queryStringParameters.q").is_none());
}

#[test]
fn a_model_with_no_unknown_fields_is_sent_as_before() {
    let times = Times::exactly(1);
    assert!(times.extra.is_empty());
    assert_eq!(
        serde_json::to_string(&times).unwrap(),
        r#"{"remainingTimes":1,"unlimited":false}"#
    );
    let mut matcher = MatcherValue::literal("!x");
    assert_eq!(
        serde_json::to_string(&matcher).unwrap(),
        r#"{"not":false,"value":"!x"}"#
    );
    matcher = MatcherValue::literal("x");
    assert_eq!(serde_json::to_string(&matcher).unwrap(), r#""x""#);
}
