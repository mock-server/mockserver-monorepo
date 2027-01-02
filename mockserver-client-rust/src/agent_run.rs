//! Requests and results for the per-run agent checks under `/mockserver/llm/`:
//! `verifyAgentRun`, `verifyToolCall`, `verifyCostBudget`,
//! `verifyStructuredOutput` and `explainAgentRun`. Every request field is
//! optional: a `None` is left out and MockServer applies its default, and a
//! `Some` is sent as written, so `""`, `0` and an empty list are sent too.

use crate::model::{serde_with_extra, Extra};
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// One agent run: the recorded requests whose header, query parameter or
/// cookie `name` carries exactly `value`. `source` is `header`,
/// `queryParameter` or `cookie`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(remote = "Self")]
pub struct AgentRun {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub source: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub value: Option<String>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(AgentRun);

impl AgentRun {
    /// The run whose requests carry header `name` with `value`.
    pub fn header(name: impl Into<String>, value: impl Into<String>) -> Self {
        Self::of("header", name, value)
    }

    /// The run whose requests carry query parameter `name` with `value`.
    pub fn query_parameter(name: impl Into<String>, value: impl Into<String>) -> Self {
        Self::of("queryParameter", name, value)
    }

    /// The run whose requests carry cookie `name` with `value`.
    pub fn cookie(name: impl Into<String>, value: impl Into<String>) -> Self {
        Self::of("cookie", name, value)
    }

    fn of(source: &str, name: impl Into<String>, value: impl Into<String>) -> Self {
        Self {
            source: Some(source.to_string()),
            name: Some(name.into()),
            value: Some(value.into()),
            extra: Extra::new(),
        }
    }
}

/// One tool an agent run should call. `arguments` is any JSON: an object the
/// call's arguments must contain, or a body matcher.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct ExpectedTool {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub arguments: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub min_calls: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_calls: Option<u64>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(ExpectedTool);

impl ExpectedTool {
    /// A call to the tool `name`.
    pub fn new(name: impl Into<String>) -> Self {
        Self {
            name: Some(name.into()),
            ..Default::default()
        }
    }

    /// The JSON the call's arguments must match.
    pub fn arguments(mut self, arguments: impl Into<Value>) -> Self {
        self.arguments = Some(arguments.into());
        self
    }

    /// The fewest matching calls.
    pub fn min_calls(mut self, min_calls: u64) -> Self {
        self.min_calls = Some(min_calls);
        self
    }

    /// The most matching calls.
    pub fn max_calls(mut self, max_calls: u64) -> Self {
        self.max_calls = Some(max_calls);
        self
    }
}

/// The body of `PUT /mockserver/llm/verifyAgentRun`. `order` is `STRICT`,
/// `IN_ORDER` or `ANY_ORDER`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct AgentRunCheck {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run: Option<AgentRun>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub order: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub expected_tools: Option<Vec<ExpectedTool>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_tool_calls: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_cost_usd: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(AgentRunCheck);

impl AgentRunCheck {
    /// A check of `run`, with nothing else set.
    pub fn new(run: AgentRun) -> Self {
        Self {
            run: Some(run),
            ..Default::default()
        }
    }

    /// The LLM provider, such as `OPENAI`, or `AUTO`.
    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    /// How the expected tools are ordered.
    pub fn order(mut self, order: impl Into<String>) -> Self {
        self.order = Some(order.into());
        self
    }

    /// Adds one expected tool.
    pub fn expected_tool(mut self, tool: ExpectedTool) -> Self {
        self.expected_tools.get_or_insert_with(Vec::new).push(tool);
        self
    }

    /// Sets the expected tools, replacing any added so far. An empty list is
    /// sent as `[]`: with order `STRICT`, the run must make no tool calls.
    pub fn expected_tools(mut self, tools: impl IntoIterator<Item = ExpectedTool>) -> Self {
        self.expected_tools = Some(tools.into_iter().collect());
        self
    }

    /// The most tool calls the run may make.
    pub fn max_tool_calls(mut self, max_tool_calls: u64) -> Self {
        self.max_tool_calls = Some(max_tool_calls);
        self
    }

    /// The most the run's model calls may cost, in USD.
    pub fn max_cost_usd(mut self, max_cost_usd: f64) -> Self {
        self.max_cost_usd = Some(max_cost_usd);
        self
    }

    /// Only model calls whose path matches this, exactly or as a regex.
    pub fn path(mut self, path: impl Into<String>) -> Self {
        self.path = Some(path.into());
        self
    }

    /// The model to price every call at.
    pub fn model(mut self, model: impl Into<String>) -> Self {
        self.model = Some(model.into());
        self
    }
}

/// The body of `PUT /mockserver/llm/verifyToolCall`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct ToolCallCheck {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tool_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub arguments_regex: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub at_least: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub at_most: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run: Option<AgentRun>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(ToolCallCheck);

impl ToolCallCheck {
    /// A check of calls to `tool_name`, with nothing else set.
    pub fn new(tool_name: impl Into<String>) -> Self {
        Self {
            tool_name: Some(tool_name.into()),
            ..Default::default()
        }
    }

    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    pub fn arguments_regex(mut self, regex: impl Into<String>) -> Self {
        self.arguments_regex = Some(regex.into());
        self
    }

    pub fn at_least(mut self, at_least: u64) -> Self {
        self.at_least = Some(at_least);
        self
    }

    pub fn at_most(mut self, at_most: u64) -> Self {
        self.at_most = Some(at_most);
        self
    }

    /// Only model calls whose path matches this, exactly or as a regex.
    pub fn path(mut self, path: impl Into<String>) -> Self {
        self.path = Some(path.into());
        self
    }

    pub fn run(mut self, run: AgentRun) -> Self {
        self.run = Some(run);
        self
    }
}

/// The body of `PUT /mockserver/llm/verifyCostBudget`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct CostBudgetCheck {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub max_cost_usd: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run: Option<AgentRun>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(CostBudgetCheck);

impl CostBudgetCheck {
    /// A check with nothing set.
    pub fn new() -> Self {
        Self::default()
    }

    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    pub fn max_cost_usd(mut self, max_cost_usd: f64) -> Self {
        self.max_cost_usd = Some(max_cost_usd);
        self
    }

    pub fn model(mut self, model: impl Into<String>) -> Self {
        self.model = Some(model.into());
        self
    }

    /// Only model calls whose path matches this, exactly or as a regex.
    pub fn path(mut self, path: impl Into<String>) -> Self {
        self.path = Some(path.into());
        self
    }

    pub fn run(mut self, run: AgentRun) -> Self {
        self.run = Some(run);
        self
    }
}

/// The body of `PUT /mockserver/llm/verifyStructuredOutput`. `schema` is a
/// JSON schema, as JSON or as its text.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct StructuredOutputCheck {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub schema: Option<Value>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run: Option<AgentRun>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(StructuredOutputCheck);

impl StructuredOutputCheck {
    /// A check against `schema`, with nothing else set.
    pub fn new(schema: impl Into<Value>) -> Self {
        Self {
            schema: Some(schema.into()),
            ..Default::default()
        }
    }

    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    /// Only model calls whose path matches this, exactly or as a regex.
    pub fn path(mut self, path: impl Into<String>) -> Self {
        self.path = Some(path.into());
        self
    }

    pub fn run(mut self, run: AgentRun) -> Self {
        self.run = Some(run);
        self
    }
}

/// The body of `PUT /mockserver/llm/explainAgentRun`.
#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase", remote = "Self")]
pub struct AgentRunExplainRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub provider: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub run: Option<AgentRun>,

    /// Fields this model does not name, kept when read and sent back unchanged.
    /// A key that is also a typed field here is sent once, with the typed value.
    #[serde(flatten, default)]
    pub extra: Extra,
}

serde_with_extra!(AgentRunExplainRequest);

impl AgentRunExplainRequest {
    /// A summary of `run`, with nothing else set.
    pub fn new(run: AgentRun) -> Self {
        Self {
            run: Some(run),
            ..Default::default()
        }
    }

    pub fn provider(mut self, provider: impl Into<String>) -> Self {
        self.provider = Some(provider.into());
        self
    }

    /// Only model calls whose path matches this, exactly or as a regex.
    pub fn path(mut self, path: impl Into<String>) -> Self {
        self.path = Some(path.into());
        self
    }
}

/// What MockServer saw of the run.
#[derive(Debug, Clone, Default, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
#[non_exhaustive]
pub struct AgentRunObserved {
    pub model_calls: u64,
    pub tool_call_count: u64,
    pub tool_calls: Vec<String>,
    pub cost_usd: Option<f64>,
    pub cost_low_usd: Option<f64>,
    pub price_source: Option<String>,
    pub prices_as_of: Option<String>,
}

/// One problem MockServer found. A newer server may send a `kind` this
/// client does not know.
#[derive(Debug, Clone, Default, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
#[non_exhaustive]
pub struct AgentRunProblem {
    pub kind: String,
    pub location: Option<String>,
    pub expected: Option<String>,
    pub found: Option<String>,
    pub message: String,
    pub hint: Option<String>,
    pub schema_problems: Option<Value>,
}

/// MockServer's verdict on an agent run. `result` is `PASS`, `FAIL` or
/// `INCONCLUSIVE`, or a value a newer server sends. `passed` is true only
/// when MockServer answered 202: an INCONCLUSIVE run is not a pass. `text` is
/// the verdict worded for a failure message. `raw` is the body as sent, with
/// every field this client does not know.
#[derive(Debug, Clone, Default, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
#[non_exhaustive]
pub struct AgentRunVerdict {
    #[serde(skip)]
    pub status_code: u16,
    #[serde(skip)]
    pub passed: bool,
    #[serde(skip)]
    pub raw: Value,
    pub result: String,
    pub run: Option<AgentRun>,
    pub summary: String,
    pub text: String,
    pub observed: AgentRunObserved,
    pub problems: Vec<AgentRunProblem>,
}

/// The answer to a tool-call, cost-budget or structured-output check.
/// `passed` is true only when MockServer answered 202. `result`, `summary`,
/// `text` and `problems` are the verdict's own fields, as in an
/// [`AgentRunVerdict`]; `body` is the whole JSON as sent, with the check's
/// own fields.
#[derive(Debug, Clone, Default, PartialEq)]
#[non_exhaustive]
pub struct AgentCheckResult {
    pub status_code: u16,
    pub passed: bool,
    pub result: String,
    pub summary: String,
    pub text: String,
    pub problems: Vec<AgentRunProblem>,
    pub body: Value,
}

#[derive(Default, Deserialize)]
#[serde(default)]
struct CheckVerdict {
    result: String,
    summary: String,
    text: String,
    problems: Vec<AgentRunProblem>,
}

pub(crate) fn parse_body(text: &str) -> serde_json::Result<Value> {
    if text.trim().is_empty() {
        Ok(Value::Null)
    } else {
        serde_json::from_str(text)
    }
}

impl AgentRunVerdict {
    pub(crate) fn from_answer(status: u16, text: &str) -> serde_json::Result<Self> {
        let raw = parse_body(text)?;
        let mut verdict: AgentRunVerdict = if raw.is_null() {
            AgentRunVerdict::default()
        } else {
            serde_json::from_value(raw.clone())?
        };
        verdict.status_code = status;
        verdict.passed = status == 202;
        verdict.raw = raw;
        Ok(verdict)
    }
}

impl AgentCheckResult {
    pub(crate) fn from_answer(status: u16, text: &str) -> serde_json::Result<Self> {
        let body = parse_body(text)?;
        let verdict: CheckVerdict = if body.is_null() {
            CheckVerdict::default()
        } else {
            serde_json::from_value(body.clone())?
        };
        Ok(AgentCheckResult {
            status_code: status,
            passed: status == 202,
            result: verdict.result,
            summary: verdict.summary,
            text: verdict.text,
            problems: verdict.problems,
            body,
        })
    }
}
