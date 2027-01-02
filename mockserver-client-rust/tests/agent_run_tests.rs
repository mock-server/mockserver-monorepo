//! Every case in `test-fixtures/agent-runs`: the typed request sends exactly the
//! fixture's JSON, and the answer decodes as a verdict, a failed verification
//! or a server error.

use std::path::PathBuf;
use std::sync::mpsc;
use std::thread;

use mockserver_client::*;
use serde_json::{json, Value};

fn fixtures() -> Vec<(String, Value)> {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../test-fixtures/agent-runs");
    let mut paths: Vec<PathBuf> = std::fs::read_dir(&dir)
        .expect("read test-fixtures/agent-runs")
        .map(|entry| entry.unwrap().path())
        .filter(|path| path.extension().is_some_and(|ext| ext == "json"))
        .collect();
    paths.sort();
    assert!(!paths.is_empty());
    paths
        .iter()
        .map(|path| {
            let name = path.file_stem().unwrap().to_string_lossy().to_string();
            (name, serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap())
        })
        .collect()
}

fn fixture(name: &str) -> Value {
    fixtures()
        .into_iter()
        .find(|(n, _)| n == name)
        .unwrap_or_else(|| panic!("fixture {name} not found"))
        .1
}

struct Sent {
    method: String,
    url: String,
    body: String,
}

/// A one-request stub answering with `status` and `body`.
fn stub(status: u16, body: String) -> (MockServerClient, mpsc::Receiver<Sent>) {
    let server = tiny_http::Server::http("127.0.0.1:0").expect("bind stub server");
    let port = match server.server_addr() {
        tiny_http::ListenAddr::IP(addr) => addr.port(),
        #[allow(unreachable_patterns)]
        _ => panic!("expected IP listen address"),
    };
    let (tx, rx) = mpsc::channel();
    let content_type = tiny_http::Header::from_bytes("Content-Type", "application/json").unwrap();
    thread::spawn(move || {
        let mut request = server.recv().expect("stub recv");
        let mut sent = String::new();
        request.as_reader().read_to_string(&mut sent).ok();
        tx.send(Sent {
            method: request.method().as_str().to_string(),
            url: request.url().to_string(),
            body: sent,
        })
        .ok();
        let response = tiny_http::Response::from_string(body)
            .with_status_code(tiny_http::StatusCode(status))
            .with_header(content_type);
        request.respond(response).ok();
    });
    (ClientBuilder::new("127.0.0.1", port).build().expect("build client"), rx)
}

fn answering(fixture: &Value) -> (MockServerClient, mpsc::Receiver<Sent>) {
    let status = fixture["response"]["status"].as_u64().unwrap() as u16;
    stub(status, serde_json::to_string_pretty(&fixture["response"]["json"]).unwrap())
}

enum Answer {
    Verdict(Box<AgentRunVerdict>),
    Check(AgentCheckResult),
    Explain(Value),
}

/// Decodes the fixture's body into the typed request and calls the matching method:
/// the check form when `verify` is false.
fn call(client: &MockServerClient, fixture: &Value, verify: bool) -> Result<Answer> {
    let body = fixture["request"]["body"].clone();
    match fixture["request"]["path"].as_str().unwrap() {
        "/mockserver/llm/verifyAgentRun" => {
            let check: AgentRunCheck = serde_json::from_value(body).unwrap();
            if verify { client.verify_agent_run(&check) } else { client.check_agent_run(&check) }
                .map(|verdict| Answer::Verdict(Box::new(verdict)))
        }
        "/mockserver/llm/verifyToolCall" => {
            let check: ToolCallCheck = serde_json::from_value(body).unwrap();
            if verify { client.verify_tool_call(&check) } else { client.check_tool_call(&check) }.map(Answer::Check)
        }
        "/mockserver/llm/verifyCostBudget" => {
            let check: CostBudgetCheck = serde_json::from_value(body).unwrap();
            if verify { client.verify_cost_budget(&check) } else { client.check_cost_budget(&check) }.map(Answer::Check)
        }
        "/mockserver/llm/verifyStructuredOutput" => {
            let check: StructuredOutputCheck = serde_json::from_value(body).unwrap();
            if verify { client.verify_structured_output(&check) } else { client.check_structured_output(&check) }
                .map(Answer::Check)
        }
        "/mockserver/llm/explainAgentRun" => {
            let request: AgentRunExplainRequest = serde_json::from_value(body).unwrap();
            client.explain_agent_run(&request).map(Answer::Explain)
        }
        other => panic!("no method for {other}"),
    }
}

/// The message an error answer surfaces: its text, else the raw body.
fn verdict_text(raw: &str) -> String {
    let json: Value = serde_json::from_str(raw).unwrap();
    json.get("text").and_then(Value::as_str).map(str::to_string).unwrap_or_else(|| raw.to_string())
}

#[test]
fn every_fixture_sends_its_body_and_the_check_form_decodes_the_answer() {
    for (name, fixture) in fixtures() {
        let (client, rx) = answering(&fixture);
        let answer = call(&client, &fixture, false);
        let sent = rx.recv().unwrap();
        assert_eq!(sent.method, fixture["request"]["method"], "{name}");
        assert_eq!(sent.url, fixture["request"]["path"], "{name}");
        let sent_body: Value = serde_json::from_str(&sent.body).unwrap();
        assert_eq!(sent_body, fixture["request"]["body"], "{name}: the typed request must send exactly the fixture body");

        let status = fixture["response"]["status"].as_u64().unwrap() as u16;
        let json = &fixture["response"]["json"];
        match answer {
            Err(Error::Server(e)) => {
                assert_eq!(status, 400, "{name}");
                assert_eq!(e.status, 400, "{name}");
                assert_eq!(e.message(), verdict_text(&json.to_string()), "{name}");
            }
            Err(other) => panic!("{name}: unexpected error {other:?}"),
            Ok(Answer::Verdict(verdict)) => {
                assert_eq!(verdict.status_code, status, "{name}");
                assert_eq!(verdict.passed, status == 202, "{name}");
                assert_eq!(verdict.result, json["result"], "{name}");
                assert_eq!(verdict.summary, json["summary"], "{name}");
                assert_eq!(verdict.text, json["text"], "{name}");
                assert_eq!(verdict.observed.model_calls, json["observed"]["modelCalls"].as_u64().unwrap(), "{name}");
                let problems = json["problems"].as_array().unwrap();
                assert_eq!(verdict.problems.len(), problems.len(), "{name}");
                if let Some(first) = problems.first() {
                    assert_eq!(verdict.problems[0].kind, first["kind"], "{name}");
                }
                assert_eq!(&verdict.raw, json, "{name}");
            }
            Ok(Answer::Check(result)) => {
                assert_eq!(result.status_code, status, "{name}");
                assert_eq!(result.passed, status == 202, "{name}");
                assert_eq!(result.result, json["result"], "{name}");
                assert_eq!(result.summary, json["summary"], "{name}");
                assert_eq!(result.text, json["text"], "{name}");
                let problems = json["problems"].as_array().unwrap();
                assert_eq!(result.problems.len(), problems.len(), "{name}");
                if let Some(first) = problems.first() {
                    assert_eq!(result.problems[0].kind, first["kind"], "{name}");
                }
                assert_eq!(&result.body, json, "{name}");
            }
            Ok(Answer::Explain(body)) => {
                assert_eq!(status, 200, "{name}");
                assert_eq!(&body, json, "{name}");
            }
        }
    }
}

#[test]
fn every_fixture_verify_form_passes_on_202_and_fails_on_406_in_the_servers_words() {
    for (name, fixture) in fixtures() {
        if fixture["request"]["path"] == "/mockserver/llm/explainAgentRun" {
            continue;
        }
        let (client, _rx) = answering(&fixture);
        let served = serde_json::to_string_pretty(&fixture["response"]["json"]).unwrap();
        match (fixture["response"]["status"].as_u64().unwrap(), call(&client, &fixture, true)) {
            (202, Ok(_)) => {}
            (406, Err(Error::VerificationFailure(failure))) => {
                assert_eq!(failure, verdict_text(&served), "{name}");
                assert_eq!(failure.body, served, "{name}: the error keeps the body as sent");
                if name.ends_with("-inconclusive") {
                    assert!(failure.starts_with("INCONCLUSIVE: "), "{name}: {failure}");
                }
            }
            (400, Err(Error::Server(e))) => {
                assert_eq!(e.status, 400, "{name}");
                assert_eq!(e.message(), verdict_text(&served), "{name}");
            }
            (status, other) => panic!("{name}: a {status} gave {:?}", other.err()),
        }
    }
}

#[test]
fn a_failed_tool_call_reads_as_the_servers_message() {
    let (client, _rx) = answering(&fixture("verifyToolCall-fail"));
    match client.verify_tool_call(&ToolCallCheck::new("cancel").provider("OPENAI")) {
        Err(Error::VerificationFailure(message)) => {
            assert!(message.starts_with("FAIL: cancel was not called\n- cancel was not called"), "{message}")
        }
        other => panic!("expected a VerificationFailure, got {other:?}"),
    }
}

#[test]
fn a_newer_servers_verdict_decodes_and_is_not_a_pass() {
    let (client, _rx) = answering(&fixture("verifyAgentRun-newer-server"));
    let verdict = client.check_agent_run(&AgentRunCheck::new(AgentRun::header("x-eval-run", "paris-4"))).unwrap();
    assert_eq!(verdict.result, "PARTIAL");
    assert!(verdict.text.starts_with("PARTIAL: "), "{}", verdict.text);
    assert!(!verdict.passed);
    assert_eq!(verdict.problems[1].kind, "LOOPED_TOOL");
    assert_eq!(verdict.raw["confidence"], json!(0.4));
    assert_eq!(verdict.raw["problems"][0]["severity"], "HIGH");
}

#[test]
fn an_inconclusive_cost_budget_fails_the_verify_form_and_is_not_a_pass() {
    let check = CostBudgetCheck::new()
        .provider("OPENAI")
        .max_cost_usd(0.05)
        .run(AgentRun::header("x-eval-run", "local-1"));
    let (client, _rx) = answering(&fixture("verifyCostBudget-inconclusive"));
    match client.verify_cost_budget(&check) {
        Err(Error::VerificationFailure(failure)) => {
            assert!(failure.starts_with("INCONCLUSIVE:"), "{failure}");
            assert!(failure.body.contains("INCOMPLETE_EVIDENCE"), "{}", failure.body);
        }
        other => panic!("expected a VerificationFailure, got {other:?}"),
    }
    let (client, _rx) = answering(&fixture("verifyCostBudget-inconclusive"));
    let result = client.check_cost_budget(&check).unwrap();
    assert_eq!(result.result, "INCONCLUSIVE");
    assert!(!result.passed);
    assert_eq!(result.problems[0].kind, "INCOMPLETE_EVIDENCE");
}

#[test]
fn a_failed_check_without_text_reads_as_the_whole_body() {
    let body = r#"{"result":"FAIL","passed":false,"message":"an older message"}"#;
    let (client, _rx) = stub(406, body.to_string());
    match client.verify_tool_call(&ToolCallCheck::new("cancel")) {
        Err(Error::VerificationFailure(failure)) => {
            assert_eq!(failure, body);
            assert_eq!(failure.body, body);
            assert_eq!(String::from(failure), body);
        }
        other => panic!("expected a VerificationFailure, got {other:?}"),
    }
}

#[test]
fn the_builder_sends_the_pass_fixture_body() {
    let fixture = fixture("verifyAgentRun-pass");
    let (client, rx) = answering(&fixture);
    let check = AgentRunCheck::new(AgentRun::header("x-eval-run", "paris-3"))
        .provider("AUTO")
        .order("IN_ORDER")
        .expected_tool(ExpectedTool::new("search").arguments(json!({"city": "Paris"})))
        .expected_tool(ExpectedTool::new("book").max_calls(1))
        .max_tool_calls(4)
        .max_cost_usd(0.05);
    let verdict = client.verify_agent_run(&check).unwrap();
    assert!(verdict.passed);
    assert_eq!(verdict.result, "PASS");
    assert_eq!(verdict.observed.cost_usd, Some(0.00975));
    let sent: Value = serde_json::from_str(&rx.recv().unwrap().body).unwrap();
    assert_eq!(sent, fixture["request"]["body"]);
}

#[test]
fn zero_limits_are_sent_and_an_empty_check_sends_no_defaults() {
    let (client, rx) = stub(202, "{}".to_string());
    let check = AgentRunCheck {
        max_tool_calls: Some(0),
        max_cost_usd: Some(0.0),
        ..Default::default()
    }
    .expected_tool(ExpectedTool::new("x").min_calls(0));
    client.check_agent_run(&check).unwrap();
    let sent: Value = serde_json::from_str(&rx.recv().unwrap().body).unwrap();
    assert_eq!(sent, json!({"expectedTools": [{"name": "x", "minCalls": 0}], "maxToolCalls": 0, "maxCostUsd": 0.0}));

    let (client, rx) = stub(202, "{}".to_string());
    client.check_cost_budget(&CostBudgetCheck::new()).unwrap();
    assert_eq!(rx.recv().unwrap().body, "{}");
}

#[test]
fn other_statuses_are_server_errors_and_an_empty_406_fails_closed() {
    let (client, _rx) = stub(406, String::new());
    match client.verify_agent_run(&AgentRunCheck::default()) {
        Err(Error::VerificationFailure(message)) => assert_eq!(message, "HTTP 406"),
        other => panic!("expected a VerificationFailure, got {other:?}"),
    }
    let (client, _rx) = stub(200, r#"{"result":"PASS"}"#.to_string());
    match client.check_agent_run(&AgentRunCheck::default()) {
        Err(Error::Server(e)) => assert_eq!(e.status, 200),
        other => panic!("a 200 is not a pass: {other:?}"),
    }
    let (client, _rx) = stub(503, r#"{"error":"stopping"}"#.to_string());
    match client.verify_structured_output(&StructuredOutputCheck::new("{}")) {
        Err(Error::Server(e)) => {
            assert_eq!(e.status, 503);
            assert_eq!(e.message(), "stopping");
        }
        other => panic!("expected a 503 Error::Server, got {other:?}"),
    }
    let (client, _rx) = stub(429, r#"{"error":"busy"}"#.to_string());
    match client.explain_agent_run(&AgentRunExplainRequest::default()) {
        Err(Error::Server(e)) => assert_eq!(e.status, 429),
        other => panic!("expected a 429 Error::Server, got {other:?}"),
    }
}

/// JSON equality that compares numbers by value, so `0` equals `0.0`.
fn same_json(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Number(x), Value::Number(y)) => x.as_f64() == y.as_f64(),
        (Value::Array(x), Value::Array(y)) => x.len() == y.len() && x.iter().zip(y).all(|(x, y)| same_json(x, y)),
        (Value::Object(x), Value::Object(y)) => {
            x.len() == y.len() && x.iter().all(|(k, v)| y.get(k).is_some_and(|w| same_json(v, w)))
        }
        _ => a == b,
    }
}

enum Built {
    Agent(AgentRunCheck),
    ToolCall(ToolCallCheck),
    Cost(CostBudgetCheck),
    Output(StructuredOutputCheck),
    Explain(AgentRunExplainRequest),
}

/// Each case of `requests/empty-and-zero-values.json`, built the way a caller would.
fn empty_and_zero_check(name: &str) -> Built {
    let empty_run = || AgentRun {
        source: Some(String::new()),
        name: Some(String::new()),
        value: Some(String::new()),
        extra: Extra::new(),
    };
    match name {
        "verifyAgentRun-empty-values" => Built::Agent(
            AgentRunCheck::new(empty_run())
                .provider("")
                .order("STRICT")
                .expected_tools([])
                .max_tool_calls(0)
                .max_cost_usd(0.0)
                .path("")
                .model(""),
        ),
        "verifyAgentRun-zero-tool" => Built::Agent(
            AgentRunCheck::default()
                .order("")
                .expected_tool(ExpectedTool::new("").arguments(json!({})).min_calls(0).max_calls(0))
                .max_cost_usd(0.0),
        ),
        "verifyAgentRun-unset" => Built::Agent(AgentRunCheck::default()),
        "verifyToolCall-empty-values" => Built::ToolCall(
            ToolCallCheck::new("")
                .provider("")
                .arguments_regex("")
                .at_least(0)
                .at_most(0)
                .path("")
                .run(empty_run()),
        ),
        "verifyCostBudget-empty-values" => Built::Cost(
            CostBudgetCheck::new().provider("").max_cost_usd(0.0).model("").path("").run(empty_run()),
        ),
        "verifyCostBudget-unset" => Built::Cost(CostBudgetCheck::new()),
        "verifyStructuredOutput-empty-values" => {
            Built::Output(StructuredOutputCheck::new(json!({})).provider("").path("").run(empty_run()))
        }
        "explainAgentRun-empty-values" => {
            Built::Explain(AgentRunExplainRequest::new(empty_run()).provider("").path(""))
        }
        "explainAgentRun-unset" => Built::Explain(AgentRunExplainRequest::default()),
        other => panic!("no check built for case {other}"),
    }
}

#[test]
fn empty_and_zero_values_are_sent_as_written() {
    let path = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../test-fixtures/agent-runs/requests/empty-and-zero-values.json");
    let fixture: Value = serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
    let cases = fixture["cases"].as_array().unwrap();
    assert_eq!(cases.len(), 9);
    for case in cases {
        let name = case["name"].as_str().unwrap();
        let (status, answer) = if case["check"] == "explainAgentRun" { (200, "{}") } else { (202, "{}") };
        let (client, rx) = stub(status, answer.to_string());
        match empty_and_zero_check(name) {
            Built::Agent(check) => client.check_agent_run(&check).map(|_| ()),
            Built::ToolCall(check) => client.check_tool_call(&check).map(|_| ()),
            Built::Cost(check) => client.check_cost_budget(&check).map(|_| ()),
            Built::Output(check) => client.check_structured_output(&check).map(|_| ()),
            Built::Explain(request) => client.explain_agent_run(&request).map(|_| ()),
        }
        .unwrap_or_else(|e| panic!("{name}: {e:?}"));
        let sent = rx.recv().unwrap();
        assert_eq!(sent.url, format!("/mockserver/llm/{}", case["check"].as_str().unwrap()), "{name}");
        let body: Value = serde_json::from_str(&sent.body).unwrap();
        assert!(same_json(&body, &case["body"]), "{name}: sent {body}, want {}", case["body"]);
    }
}
