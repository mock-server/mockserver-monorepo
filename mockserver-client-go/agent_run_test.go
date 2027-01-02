package mockserver

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
)

type agentRunFixture struct {
	name    string
	Request struct {
		Method string          `json:"method"`
		Path   string          `json:"path"`
		Body   json.RawMessage `json:"body"`
	} `json:"request"`
	Response struct {
		Status int             `json:"status"`
		JSON   json.RawMessage `json:"json"`
	} `json:"response"`
}

func agentRunFixtures(t *testing.T) []agentRunFixture {
	t.Helper()
	files, err := filepath.Glob(filepath.Join("..", "test-fixtures", "agent-runs", "*.json"))
	if err != nil || len(files) == 0 {
		t.Fatalf("no agent-run fixtures found: %v", err)
	}
	sort.Strings(files)
	var fixtures []agentRunFixture
	for _, file := range files {
		data, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		var fixture agentRunFixture
		if err := json.Unmarshal(data, &fixture); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		fixture.name = strings.TrimSuffix(filepath.Base(file), ".json")
		fixtures = append(fixtures, fixture)
	}
	return fixtures
}

type sentRequest struct {
	method, path string
	body         []byte
}

// answeringFixture serves the fixture's answer to every request and records the last request.
func answeringFixture(t *testing.T, fixture agentRunFixture, sent *sentRequest) *Client {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		*sent = sentRequest{method: r.Method, path: r.URL.Path, body: body}
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(fixture.Response.Status)
		_, _ = w.Write(fixture.Response.JSON)
	}))
	t.Cleanup(server.Close)
	return NewFromURL(server.URL)
}

func semanticJSON(t *testing.T, raw []byte) interface{} {
	t.Helper()
	var value interface{}
	if err := json.Unmarshal(raw, &value); err != nil {
		t.Fatalf("not JSON: %v: %s", err, raw)
	}
	return value
}

// typedRequest decodes the fixture's body into the client's typed request, so the
// test proves the typed request sends exactly that JSON, with nothing added.
func typedRequest(t *testing.T, fixture agentRunFixture) interface{} {
	t.Helper()
	var target interface{}
	switch fixture.Request.Path {
	case "/mockserver/llm/verifyAgentRun":
		target = &AgentRunCheck{}
	case "/mockserver/llm/verifyToolCall":
		target = &ToolCallCheck{}
	case "/mockserver/llm/verifyCostBudget":
		target = &CostBudgetCheck{}
	case "/mockserver/llm/verifyStructuredOutput":
		target = &StructuredOutputCheck{}
	case "/mockserver/llm/explainAgentRun":
		target = &AgentRunExplainRequest{}
	default:
		t.Fatalf("no typed request for %s", fixture.Request.Path)
	}
	if err := json.Unmarshal(fixture.Request.Body, target); err != nil {
		t.Fatal(err)
	}
	return reflect.ValueOf(target).Elem().Interface()
}

func callCheck(client *Client, request interface{}) (interface{}, error) {
	switch check := request.(type) {
	case AgentRunCheck:
		return client.CheckAgentRun(check)
	case ToolCallCheck:
		return client.CheckToolCall(check)
	case CostBudgetCheck:
		return client.CheckCostBudget(check)
	case StructuredOutputCheck:
		return client.CheckStructuredOutput(check)
	case AgentRunExplainRequest:
		return client.ExplainAgentRun(check)
	}
	return nil, nil
}

// wantSentBody is the fixture's body, except that a run is always sent with its
// source, name and value (the server requires all three), so a run the fixture
// leaves partial goes out with "" for each field it leaves out.
func wantSentBody(t *testing.T, fixture agentRunFixture) interface{} {
	t.Helper()
	body := semanticJSON(t, fixture.Request.Body).(map[string]interface{})
	if run, ok := body["run"].(map[string]interface{}); ok {
		for _, field := range []string{"source", "name", "value"} {
			if _, set := run[field]; !set {
				run[field] = ""
			}
		}
	}
	return body
}

func ptrOf[T any](v T) *T { return &v }

func callVerify(client *Client, request interface{}) error {
	var err error
	switch check := request.(type) {
	case AgentRunCheck:
		_, err = client.VerifyAgentRun(check)
	case ToolCallCheck:
		_, err = client.VerifyToolCall(check)
	case CostBudgetCheck:
		_, err = client.VerifyCostBudget(check)
	case StructuredOutputCheck:
		_, err = client.VerifyStructuredOutput(check)
	}
	return err
}

// expectedVerificationText is the message an error answer surfaces: its text, else the raw body.
func expectedVerificationText(t *testing.T, raw []byte) string {
	t.Helper()
	var fields map[string]interface{}
	if err := json.Unmarshal(raw, &fields); err == nil {
		if text, ok := fields["text"].(string); ok {
			return text
		}
	}
	return string(raw)
}

func TestAgentRunFixtures_Check(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		fixture := fixture
		t.Run(fixture.name, func(t *testing.T) {
			var sent sentRequest
			client := answeringFixture(t, fixture, &sent)
			result, err := callCheck(client, typedRequest(t, fixture))

			if sent.method != fixture.Request.Method || sent.path != fixture.Request.Path {
				t.Fatalf("sent %s %s, want %s %s", sent.method, sent.path, fixture.Request.Method, fixture.Request.Path)
			}
			if got, want := semanticJSON(t, sent.body), wantSentBody(t, fixture); !reflect.DeepEqual(got, want) {
				t.Fatalf("sent body %s, want %s", sent.body, fixture.Request.Body)
			}

			status := fixture.Response.Status
			if status == 400 {
				var serverError *ServerError
				if !errors.As(err, &serverError) {
					t.Fatalf("want *ServerError, got %T: %v", err, err)
				}
				if want := expectedVerificationText(t, fixture.Response.JSON); serverError.Status != 400 || err.Error() != want {
					t.Fatalf("unexpected server error %d %q, want %q", serverError.Status, err.Error(), want)
				}
				return
			}
			if err != nil {
				t.Fatalf("unexpected error: %v", err)
			}
			wantJSON := semanticJSON(t, fixture.Response.JSON)
			switch r := result.(type) {
			case AgentRunVerdict:
				want := wantJSON.(map[string]interface{})
				if r.StatusCode != status || r.Passed != (status == 202) {
					t.Fatalf("status %d passed %v for a %d", r.StatusCode, r.Passed, status)
				}
				if r.Result != want["result"] || r.Summary != want["summary"] || r.Text != want["text"] {
					t.Fatalf("result %q summary %q text %q, want %v %v %v", r.Result, r.Summary, r.Text, want["result"], want["summary"], want["text"])
				}
				problems := want["problems"].([]interface{})
				if len(r.Problems) != len(problems) {
					t.Fatalf("%d problems, want %d", len(r.Problems), len(problems))
				}
				if len(problems) > 0 && r.Problems[0].Kind != problems[0].(map[string]interface{})["kind"] {
					t.Fatalf("first problem kind %q", r.Problems[0].Kind)
				}
				observed := want["observed"].(map[string]interface{})
				if float64(r.Observed.ModelCalls) != observed["modelCalls"].(float64) || len(r.Observed.ToolCalls) != len(observed["toolCalls"].([]interface{})) {
					t.Fatalf("observed %+v, want %v", r.Observed, observed)
				}
				if !reflect.DeepEqual(semanticJSON(t, r.Raw), wantJSON) {
					t.Fatalf("raw %s", r.Raw)
				}
			case AgentCheckResult:
				want := wantJSON.(map[string]interface{})
				if r.StatusCode != status || r.Passed != (status == 202) {
					t.Fatalf("status %d passed %v for a %d", r.StatusCode, r.Passed, status)
				}
				if r.Result != want["result"] || r.Summary != want["summary"] || r.Text != want["text"] {
					t.Fatalf("result %q summary %q text %q, want %v %v %v", r.Result, r.Summary, r.Text, want["result"], want["summary"], want["text"])
				}
				problems, _ := want["problems"].([]interface{})
				if len(r.Problems) != len(problems) {
					t.Fatalf("%d problems, want %d", len(r.Problems), len(problems))
				}
				if len(problems) > 0 && r.Problems[0].Kind != problems[0].(map[string]interface{})["kind"] {
					t.Fatalf("first problem kind %q", r.Problems[0].Kind)
				}
				if !reflect.DeepEqual(interface{}(r.Body), wantJSON) {
					t.Fatalf("body %v, want %v", r.Body, wantJSON)
				}
			case map[string]interface{}:
				if status != 200 || !reflect.DeepEqual(interface{}(r), wantJSON) {
					t.Fatalf("explain %v, want %v", r, wantJSON)
				}
			default:
				t.Fatalf("unexpected result %T", result)
			}
		})
	}
}

func TestAgentRunFixtures_Verify(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		fixture := fixture
		if fixture.Request.Path == "/mockserver/llm/explainAgentRun" {
			continue
		}
		t.Run(fixture.name, func(t *testing.T) {
			var sent sentRequest
			client := answeringFixture(t, fixture, &sent)
			err := callVerify(client, typedRequest(t, fixture))
			switch fixture.Response.Status {
			case 202:
				if err != nil {
					t.Fatalf("a 202 must pass: %v", err)
				}
			case 406:
				var verificationError *VerificationError
				if !errors.As(err, &verificationError) {
					t.Fatalf("want *VerificationError, got %T: %v", err, err)
				}
				if want := expectedVerificationText(t, fixture.Response.JSON); err.Error() != want {
					t.Fatalf("message %q, want %q", err.Error(), want)
				}
				if !reflect.DeepEqual(semanticJSON(t, []byte(verificationError.Body)), semanticJSON(t, fixture.Response.JSON)) {
					t.Fatalf("error body %s, want %s", verificationError.Body, fixture.Response.JSON)
				}
				if strings.HasSuffix(fixture.name, "-inconclusive") && !strings.HasPrefix(err.Error(), "INCONCLUSIVE: ") {
					t.Fatalf("an inconclusive verdict must say so: %s", err)
				}
			case 400:
				var serverError *ServerError
				if !errors.As(err, &serverError) || serverError.Status != 400 {
					t.Fatalf("want a 400 *ServerError, got %T: %v", err, err)
				}
				if want := expectedVerificationText(t, fixture.Response.JSON); err.Error() != want {
					t.Fatalf("message %q, want %q", err.Error(), want)
				}
			}
		})
	}
}

func TestAgentRun_ToolCallFailMessageIsTheServers(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		if fixture.name != "verifyToolCall-fail" {
			continue
		}
		var sent sentRequest
		client := answeringFixture(t, fixture, &sent)
		_, err := client.VerifyToolCall(ToolCallCheck{Provider: ptrOf("OPENAI"), ToolName: "cancel"})
		if err == nil || !strings.HasPrefix(err.Error(), "FAIL: cancel was not called\n- cancel was not called") {
			t.Fatalf("unexpected error %v", err)
		}
		return
	}
	t.Fatal("verifyToolCall-fail fixture not found")
}

func TestAgentRun_NewerServerVerdictDecodes(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		if fixture.name != "verifyAgentRun-newer-server" {
			continue
		}
		var sent sentRequest
		client := answeringFixture(t, fixture, &sent)
		verdict, err := client.CheckAgentRun(AgentRunCheck{Run: &AgentRun{Source: "header", Name: "x-eval-run", Value: "paris-4"}})
		if err != nil {
			t.Fatal(err)
		}
		if verdict.Result != "PARTIAL" || verdict.Passed || !strings.HasPrefix(verdict.Text, "PARTIAL: ") {
			t.Fatalf("result %q passed %v text %q", verdict.Result, verdict.Passed, verdict.Text)
		}
		if len(verdict.Problems) != 2 || verdict.Problems[1].Kind != "LOOPED_TOOL" {
			t.Fatalf("problems %+v", verdict.Problems)
		}
		if !strings.Contains(string(verdict.Raw), `"confidence"`) || !strings.Contains(string(verdict.Raw), `"severity"`) {
			t.Fatalf("raw body lost unknown fields: %s", verdict.Raw)
		}
		return
	}
	t.Fatal("verifyAgentRun-newer-server fixture not found")
}

func TestAgentRun_InconclusiveCostBudget(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		if fixture.name != "verifyCostBudget-inconclusive" {
			continue
		}
		var sent sentRequest
		client := answeringFixture(t, fixture, &sent)
		maxCost := 0.05
		check := CostBudgetCheck{Provider: ptrOf("OPENAI"), MaxCostUsd: &maxCost, Run: &AgentRun{Source: "header", Name: "x-eval-run", Value: "local-1"}}
		result, err := client.VerifyCostBudget(check)
		var verificationError *VerificationError
		if !errors.As(err, &verificationError) || !strings.HasPrefix(err.Error(), "INCONCLUSIVE:") {
			t.Fatalf("want an INCONCLUSIVE *VerificationError, got %T: %v", err, err)
		}
		if !strings.Contains(verificationError.Body, `"INCOMPLETE_EVIDENCE"`) || result.Result != "INCONCLUSIVE" {
			t.Fatalf("body %s result %q", verificationError.Body, result.Result)
		}
		checked, err := client.CheckCostBudget(check)
		if err != nil {
			t.Fatal(err)
		}
		if checked.Result != "INCONCLUSIVE" || checked.Passed || len(checked.Problems) != 1 || checked.Problems[0].Kind != "INCOMPLETE_EVIDENCE" {
			t.Fatalf("checked %+v", checked)
		}
		return
	}
	t.Fatal("verifyCostBudget-inconclusive fixture not found")
}

func TestAgentRun_VerifyWithoutTextUsesTheWholeBody(t *testing.T) {
	body := `{"result":"FAIL","passed":false,"message":"an older message"}`
	_, err := answering(t, 406, "application/json", body, nil).VerifyToolCall(ToolCallCheck{})
	var verificationError *VerificationError
	if !errors.As(err, &verificationError) || err.Error() != body || verificationError.Body != body {
		t.Fatalf("want the whole body as the message, got %T: %v", err, err)
	}
}

func TestAgentRun_TypedCheckSendsOnlyWhatIsSet(t *testing.T) {
	for _, fixture := range agentRunFixtures(t) {
		if fixture.name != "verifyAgentRun-pass" {
			continue
		}
		var sent sentRequest
		client := answeringFixture(t, fixture, &sent)
		maxCalls, maxToolCalls, maxCost := 1, 4, 0.05
		verdict, err := client.VerifyAgentRun(AgentRunCheck{
			Provider: ptrOf("AUTO"),
			Run:      &AgentRun{Source: "header", Name: "x-eval-run", Value: "paris-3"},
			Order:    ptrOf("IN_ORDER"),
			ExpectedTools: []ExpectedTool{
				{Name: "search", Arguments: map[string]interface{}{"city": "Paris"}},
				{Name: "book", MaxCalls: &maxCalls},
			},
			MaxToolCalls: &maxToolCalls,
			MaxCostUsd:   &maxCost,
		})
		if err != nil {
			t.Fatal(err)
		}
		if !verdict.Passed || verdict.Result != "PASS" || *verdict.Observed.CostUsd != 0.00975 {
			t.Fatalf("verdict %+v", verdict)
		}
		if got, want := semanticJSON(t, sent.body), semanticJSON(t, fixture.Request.Body); !reflect.DeepEqual(got, want) {
			t.Fatalf("sent %s, want %s", sent.body, fixture.Request.Body)
		}
		return
	}
	t.Fatal("verifyAgentRun-pass fixture not found")
}

func TestAgentRun_ZeroLimitsAreSentAndEmptyCheckSendsNothing(t *testing.T) {
	var body []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ = io.ReadAll(r.Body)
		w.WriteHeader(202)
		_, _ = w.Write([]byte(`{}`))
	}))
	defer server.Close()
	client := NewFromURL(server.URL)
	zero, zeroCost := 0, 0.0
	if _, err := client.CheckAgentRun(AgentRunCheck{MaxToolCalls: &zero, MaxCostUsd: &zeroCost, ExpectedTools: []ExpectedTool{{Name: "x", MinCalls: &zero}}}); err != nil {
		t.Fatal(err)
	}
	if string(body) != `{"maxToolCalls":0,"maxCostUsd":0,"expectedTools":[{"name":"x","minCalls":0}]}` {
		t.Fatalf("sent %s", body)
	}
	if _, err := client.CheckCostBudget(CostBudgetCheck{}); err != nil {
		t.Fatal(err)
	}
	if string(body) != `{}` {
		t.Fatalf("an empty check must send no defaults, sent %s", body)
	}
	if _, err := client.CheckToolCall(ToolCallCheck{}); err != nil {
		t.Fatal(err)
	}
	if string(body) != `{"toolName":""}` {
		t.Fatalf("a tool-call check always sends its toolName and nothing else unset, sent %s", body)
	}
}

func TestAgentRun_StrictWithEmptyExpectedToolsSendsAnEmptyList(t *testing.T) {
	var body []byte
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		body, _ = io.ReadAll(r.Body)
		w.WriteHeader(202)
		_, _ = w.Write([]byte(`{}`))
	}))
	defer server.Close()
	client := NewFromURL(server.URL)
	maxCost := 0.05
	run := &AgentRun{Source: "header", Name: "x-eval-run", Value: "paris-3"}
	if _, err := client.CheckAgentRun(AgentRunCheck{Run: run, Order: ptrOf("STRICT"), ExpectedTools: []ExpectedTool{}, MaxCostUsd: &maxCost}); err != nil {
		t.Fatal(err)
	}
	want := `{"run":{"source":"header","name":"x-eval-run","value":"paris-3"},"order":"STRICT","maxCostUsd":0.05,"expectedTools":[]}`
	if string(body) != want {
		t.Fatalf("sent %s, want %s", body, want)
	}
	if _, err := client.CheckAgentRun(AgentRunCheck{Run: run, Order: ptrOf("STRICT")}); err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(body), "expectedTools") {
		t.Fatalf("a nil ExpectedTools must be left out, sent %s", body)
	}
}

// emptyAndZeroChecks builds each case of requests/empty-and-zero-values.json
// the way a caller would.
func emptyAndZeroChecks() map[string]interface{} {
	emptyRun := &AgentRun{Source: "", Name: "", Value: ""}
	return map[string]interface{}{
		"verifyAgentRun-empty-values": AgentRunCheck{
			Provider:      ptrOf(""),
			Run:           emptyRun,
			Order:         ptrOf("STRICT"),
			ExpectedTools: []ExpectedTool{},
			MaxToolCalls:  ptrOf(0),
			MaxCostUsd:    ptrOf(0.0),
			Path:          ptrOf(""),
			Model:         ptrOf(""),
		},
		"verifyAgentRun-zero-tool": AgentRunCheck{
			Order:         ptrOf(""),
			ExpectedTools: []ExpectedTool{{Name: "", Arguments: map[string]interface{}{}, MinCalls: ptrOf(0), MaxCalls: ptrOf(0)}},
			MaxCostUsd:    ptrOf(0.0),
		},
		"verifyAgentRun-unset": AgentRunCheck{},
		"verifyToolCall-empty-values": ToolCallCheck{
			Provider:       ptrOf(""),
			ToolName:       "",
			ArgumentsRegex: ptrOf(""),
			AtLeast:        ptrOf(0),
			AtMost:         ptrOf(0),
			Path:           ptrOf(""),
			Run:            emptyRun,
		},
		"verifyCostBudget-empty-values": CostBudgetCheck{
			Provider:   ptrOf(""),
			MaxCostUsd: ptrOf(0.0),
			Model:      ptrOf(""),
			Path:       ptrOf(""),
			Run:        emptyRun,
		},
		"verifyCostBudget-unset": CostBudgetCheck{},
		"verifyStructuredOutput-empty-values": StructuredOutputCheck{
			Provider: ptrOf(""),
			Schema:   map[string]interface{}{},
			Path:     ptrOf(""),
			Run:      emptyRun,
		},
		"explainAgentRun-empty-values": AgentRunExplainRequest{Provider: ptrOf(""), Path: ptrOf(""), Run: emptyRun},
		"explainAgentRun-unset":        AgentRunExplainRequest{},
	}
}

func TestAgentRun_EmptyAndZeroValuesAreSentAsWritten(t *testing.T) {
	data, err := os.ReadFile(filepath.Join("..", "test-fixtures", "agent-runs", "requests", "empty-and-zero-values.json"))
	if err != nil {
		t.Fatal(err)
	}
	var fixture struct {
		Cases []struct {
			Name  string          `json:"name"`
			Check string          `json:"check"`
			Body  json.RawMessage `json:"body"`
		} `json:"cases"`
	}
	if err := json.Unmarshal(data, &fixture); err != nil {
		t.Fatal(err)
	}
	checks := emptyAndZeroChecks()
	if len(fixture.Cases) != len(checks) {
		t.Fatalf("%d fixture cases, %d built checks", len(fixture.Cases), len(checks))
	}
	for _, c := range fixture.Cases {
		c := c
		t.Run(c.Name, func(t *testing.T) {
			check, ok := checks[c.Name]
			if !ok {
				t.Fatalf("no check built for case %s", c.Name)
			}
			var sent sentRequest
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				body, _ := io.ReadAll(r.Body)
				sent = sentRequest{method: r.Method, path: r.URL.Path, body: body}
				if r.URL.Path == "/mockserver/llm/explainAgentRun" {
					w.WriteHeader(200)
				} else {
					w.WriteHeader(202)
				}
				_, _ = w.Write([]byte(`{}`))
			}))
			defer server.Close()
			if _, err := callCheck(NewFromURL(server.URL), check); err != nil {
				t.Fatal(err)
			}
			if sent.path != "/mockserver/llm/"+c.Check {
				t.Fatalf("sent to %s, want %s", sent.path, c.Check)
			}
			if got, want := semanticJSON(t, sent.body), semanticJSON(t, c.Body); !reflect.DeepEqual(got, want) {
				t.Fatalf("sent %s, want %s", sent.body, c.Body)
			}
		})
	}
}

func TestAgentRun_EmptyAndOtherStatuses(t *testing.T) {
	// An empty 406 still fails closed; a 200 is not a pass, it is the server-error type.
	if _, err := answering(t, 406, "application/json", "", nil).VerifyAgentRun(AgentRunCheck{}); err == nil || err.Error() != "HTTP 406" {
		t.Fatalf("empty 406: %v", err)
	}
	var serverError *ServerError
	if _, err := answering(t, 200, "application/json", `{"result":"PASS"}`, nil).CheckAgentRun(AgentRunCheck{}); !errors.As(err, &serverError) || serverError.Status != 200 {
		t.Fatalf("a 200 must be a *ServerError: %v", err)
	}
	if _, err := answering(t, 503, "application/json", `{"error":"stopping"}`, nil).VerifyCostBudget(CostBudgetCheck{}); !errors.As(err, &serverError) || serverError.Status != 503 || err.Error() != "stopping" {
		t.Fatalf("a 503 must be a *ServerError: %v", err)
	}
	if _, err := answering(t, 429, "application/json", `{"error":"busy"}`, nil).ExplainAgentRun(AgentRunExplainRequest{}); !errors.As(err, &serverError) || serverError.Status != 429 {
		t.Fatalf("a 429 must be a *ServerError: %v", err)
	}
}
