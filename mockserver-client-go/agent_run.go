package mockserver

import (
	"encoding/json"
	"fmt"
)

// AgentRun selects one agent run: the recorded requests whose header, query
// parameter or cookie Name carries exactly Value. Source is "header",
// "queryParameter" or "cookie". The server requires all three, so all three
// are always sent, an empty string included.
type AgentRun struct {
	Source string `json:"source"`
	Name   string `json:"name"`
	Value  string `json:"value"`
}

// ExpectedTool is one tool an agent run should call. Name is always sent.
// Arguments is any JSON value: an object the call's arguments must contain, or
// a body matcher; a nil Arguments is left out, and any other value, such as an
// empty map, is sent. A nil MinCalls or MaxCalls is left out, and the server
// applies its default.
type ExpectedTool struct {
	Name      string      `json:"name"`
	Arguments interface{} `json:"arguments,omitempty"`
	MinCalls  *int        `json:"minCalls,omitempty"`
	MaxCalls  *int        `json:"maxCalls,omitempty"`
}

// AgentRunCheck is the body of PUT /mockserver/llm/verifyAgentRun. A nil field
// is left out and the server applies its default; a set field is sent as
// written, so an empty string, a zero and an empty ExpectedTools are sent.
// Order is STRICT, IN_ORDER or ANY_ORDER. A nil ExpectedTools is left out, but
// an empty one is sent as []: with Order STRICT it means the run must make no
// tool calls. Path picks the model calls whose path matches it, exactly or as
// a regex.
type AgentRunCheck struct {
	Provider      *string        `json:"provider,omitempty"`
	Run           *AgentRun      `json:"run,omitempty"`
	Order         *string        `json:"order,omitempty"`
	ExpectedTools []ExpectedTool `json:"expectedTools,omitempty"`
	MaxToolCalls  *int           `json:"maxToolCalls,omitempty"`
	MaxCostUsd    *float64       `json:"maxCostUsd,omitempty"`
	Path          *string        `json:"path,omitempty"`
	Model         *string        `json:"model,omitempty"`
}

// MarshalJSON leaves out a nil ExpectedTools and sends an empty one as [],
// which a plain omitempty slice cannot do.
func (c AgentRunCheck) MarshalJSON() ([]byte, error) {
	type fields AgentRunCheck
	out := struct {
		fields
		ExpectedTools *[]ExpectedTool `json:"expectedTools,omitempty"`
	}{fields: fields(c)}
	if c.ExpectedTools != nil {
		out.ExpectedTools = &c.ExpectedTools
	}
	return json.Marshal(out)
}

// ToolCallCheck is the body of PUT /mockserver/llm/verifyToolCall. ToolName is
// always sent; any other nil field is left out and a set one is sent as
// written. Path picks the model calls whose path matches it, exactly or as a
// regex.
type ToolCallCheck struct {
	Provider       *string   `json:"provider,omitempty"`
	ToolName       string    `json:"toolName"`
	ArgumentsRegex *string   `json:"argumentsRegex,omitempty"`
	AtLeast        *int      `json:"atLeast,omitempty"`
	AtMost         *int      `json:"atMost,omitempty"`
	Path           *string   `json:"path,omitempty"`
	Run            *AgentRun `json:"run,omitempty"`
}

// CostBudgetCheck is the body of PUT /mockserver/llm/verifyCostBudget. A nil
// field is left out and a set one is sent as written. Path picks the model
// calls whose path matches it, exactly or as a regex.
type CostBudgetCheck struct {
	Provider   *string   `json:"provider,omitempty"`
	MaxCostUsd *float64  `json:"maxCostUsd,omitempty"`
	Model      *string   `json:"model,omitempty"`
	Path       *string   `json:"path,omitempty"`
	Run        *AgentRun `json:"run,omitempty"`
}

// StructuredOutputCheck is the body of PUT /mockserver/llm/verifyStructuredOutput.
// Schema is a JSON schema, as a JSON value or its text; a nil Schema is left
// out and any other value, such as an empty map, is sent. A nil field is left
// out and a set one is sent as written. Path picks the model calls whose path
// matches it, exactly or as a regex.
type StructuredOutputCheck struct {
	Provider *string     `json:"provider,omitempty"`
	Schema   interface{} `json:"schema,omitempty"`
	Path     *string     `json:"path,omitempty"`
	Run      *AgentRun   `json:"run,omitempty"`
}

// AgentRunExplainRequest is the body of PUT /mockserver/llm/explainAgentRun. A
// nil field is left out and a set one is sent as written. Path picks the model
// calls whose path matches it, exactly or as a regex.
type AgentRunExplainRequest struct {
	Provider *string   `json:"provider,omitempty"`
	Path     *string   `json:"path,omitempty"`
	Run      *AgentRun `json:"run,omitempty"`
}

// AgentRunObserved is what the server saw of the run.
type AgentRunObserved struct {
	ModelCalls    int      `json:"modelCalls"`
	ToolCallCount int      `json:"toolCallCount"`
	ToolCalls     []string `json:"toolCalls"`
	CostUsd       *float64 `json:"costUsd,omitempty"`
	CostLowUsd    *float64 `json:"costLowUsd,omitempty"`
	PriceSource   string   `json:"priceSource,omitempty"`
	PricesAsOf    string   `json:"pricesAsOf,omitempty"`
}

// AgentRunProblem is one problem the server found. A newer server may send a
// Kind this client does not know.
type AgentRunProblem struct {
	Kind           string          `json:"kind"`
	Location       string          `json:"location,omitempty"`
	Expected       string          `json:"expected,omitempty"`
	Found          string          `json:"found,omitempty"`
	Message        string          `json:"message"`
	Hint           string          `json:"hint,omitempty"`
	SchemaProblems json.RawMessage `json:"schemaProblems,omitempty"`
}

// AgentRunVerdict is the server's verdict on an agent run. Result is PASS,
// FAIL or INCONCLUSIVE, or a value a newer server sends. Passed is true only
// when the server answered 202; an INCONCLUSIVE run is not a pass. Text is the
// verdict worded for a failure message. Raw is the body as the server sent it,
// with every field this client does not know.
type AgentRunVerdict struct {
	StatusCode int               `json:"-"`
	Passed     bool              `json:"-"`
	Raw        json.RawMessage   `json:"-"`
	Result     string            `json:"result"`
	Run        *AgentRun         `json:"run,omitempty"`
	Summary    string            `json:"summary"`
	Text       string            `json:"text"`
	Observed   AgentRunObserved  `json:"observed"`
	Problems   []AgentRunProblem `json:"problems"`
}

// AgentCheckResult is the answer to a tool-call, cost-budget or
// structured-output check. Passed is true only when the server answered 202.
// Result, Summary, Text and Problems are the verdict's own fields, as in an
// AgentRunVerdict. Body is the server's JSON, decoded as it was sent, with
// the check's own fields.
type AgentCheckResult struct {
	StatusCode int
	Passed     bool
	Result     string
	Summary    string
	Text       string
	Problems   []AgentRunProblem
	Body       map[string]interface{}
	Raw        json.RawMessage
}

// sendAgentCheck sends one agent-run check and returns the status and body
// for a 202 or a 406; any other answer is a *ServerError.
func (c *Client) sendAgentCheck(check string, payload interface{}) (int, []byte, error) {
	body, err := json.Marshal(payload)
	if err != nil {
		return 0, nil, fmt.Errorf("mockserver: marshal %s: %w", check, err)
	}
	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/llm/"+check, body, nil)
	if err != nil {
		return 0, nil, err
	}
	if statusCode != 202 && statusCode != 406 {
		return 0, nil, newServerError(statusCode, respBody)
	}
	return statusCode, respBody, nil
}

func decodeAgentRunVerdict(statusCode int, respBody []byte) (AgentRunVerdict, error) {
	verdict := AgentRunVerdict{}
	if len(respBody) > 0 {
		if err := json.Unmarshal(respBody, &verdict); err != nil {
			return AgentRunVerdict{StatusCode: statusCode}, fmt.Errorf("mockserver: unmarshal agent run verdict: %w", err)
		}
	}
	verdict.StatusCode = statusCode
	verdict.Passed = statusCode == 202
	verdict.Raw = json.RawMessage(respBody)
	return verdict, nil
}

func decodeAgentCheckResult(check string, statusCode int, respBody []byte) (AgentCheckResult, error) {
	result := AgentCheckResult{StatusCode: statusCode, Passed: statusCode == 202, Raw: json.RawMessage(respBody)}
	if len(respBody) > 0 {
		var verdict struct {
			Result   string            `json:"result"`
			Summary  string            `json:"summary"`
			Text     string            `json:"text"`
			Problems []AgentRunProblem `json:"problems"`
		}
		if err := json.Unmarshal(respBody, &verdict); err != nil {
			return result, fmt.Errorf("mockserver: unmarshal %s result: %w", check, err)
		}
		result.Result, result.Summary, result.Text, result.Problems = verdict.Result, verdict.Summary, verdict.Text, verdict.Problems
		if err := json.Unmarshal(respBody, &result.Body); err != nil {
			return result, fmt.Errorf("mockserver: unmarshal %s result: %w", check, err)
		}
	}
	return result, nil
}

// agentVerificationError is the error for a check that did not pass (406):
// its message is the body's text when that is a JSON string, else the whole
// body, and Body is the body as sent.
func agentVerificationError(respBody []byte) *VerificationError {
	body := capped(string(respBody))
	var fields map[string]json.RawMessage
	if json.Unmarshal(respBody, &fields) == nil {
		if text, ok := jsonStringOk(fields["text"]); ok {
			return &VerificationError{Message: capped(text), Body: body}
		}
	}
	if body == "" {
		return &VerificationError{Message: "HTTP 406"}
	}
	return &VerificationError{Message: body, Body: body}
}

func (c *Client) checkAgentResult(check string, payload interface{}) (AgentCheckResult, error) {
	statusCode, respBody, err := c.sendAgentCheck(check, payload)
	if err != nil {
		return AgentCheckResult{}, err
	}
	return decodeAgentCheckResult(check, statusCode, respBody)
}

func (c *Client) verifyAgentResult(check string, payload interface{}) (AgentCheckResult, error) {
	statusCode, respBody, err := c.sendAgentCheck(check, payload)
	if err != nil {
		return AgentCheckResult{}, err
	}
	if statusCode == 406 {
		result, _ := decodeAgentCheckResult(check, statusCode, respBody)
		return result, agentVerificationError(respBody)
	}
	return decodeAgentCheckResult(check, statusCode, respBody)
}
