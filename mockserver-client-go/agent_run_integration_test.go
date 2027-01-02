package mockserver_test

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"testing"
	"time"

	mockserver "github.com/mock-server/mockserver-monorepo/mockserver-client-go/v9"
)

func sendAgentJSON(t *testing.T, method, url string, body interface{}, headers map[string]string) int {
	t.Helper()
	data, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	request, err := http.NewRequest(method, url, bytes.NewReader(data))
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Content-Type", "application/json")
	for name, value := range headers {
		request.Header.Set(name, value)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	_, _ = io.ReadAll(response.Body)
	return response.StatusCode
}

// recordAgentRun scripts an OpenAI agent that calls search, then answers, all carrying x-eval-run: run.
func recordAgentRun(t *testing.T, baseURL, run string) {
	t.Helper()
	question := map[string]interface{}{"role": "user", "content": "Book a hotel in Paris"}
	toolCall := map[string]interface{}{"role": "assistant", "content": nil, "tool_calls": []interface{}{
		map[string]interface{}{"id": "call_1", "type": "function",
			"function": map[string]interface{}{"name": "search", "arguments": `{"city":"Paris"}`}}}}
	answer := map[string]interface{}{"role": "assistant", "content": `{"hotel":"Ritz"}`}
	replies := []map[string]interface{}{toolCall, answer}
	var expectations []interface{}
	for turn, reply := range replies {
		finish := "stop"
		if turn == 0 {
			finish = "tool_calls"
		}
		completion, _ := json.Marshal(map[string]interface{}{
			"id": fmt.Sprintf("chatcmpl-%d", turn+1), "object": "chat.completion", "created": turn + 1, "model": "gpt-4o",
			"choices": []interface{}{map[string]interface{}{"index": 0, "message": reply, "finish_reason": finish}},
			"usage":   map[string]interface{}{"prompt_tokens": 1000 + 100*turn, "completion_tokens": 50, "total_tokens": 1050 + 100*turn},
		})
		expectations = append(expectations, map[string]interface{}{
			"priority": 100 - turn, "times": map[string]interface{}{"remainingTimes": 1},
			"httpRequest": map[string]interface{}{"method": "POST", "path": "/v1/chat/completions",
				"headers": map[string]interface{}{"x-eval-run": []string{run}}},
			"httpResponse": map[string]interface{}{"headers": map[string]interface{}{"content-type": []string{"application/json"}},
				"body": string(completion)},
		})
	}
	if status := sendAgentJSON(t, "PUT", baseURL+"/mockserver/expectation", expectations, nil); status != 201 {
		t.Fatalf("expectation status %d", status)
	}
	histories := [][]interface{}{
		{question},
		{question, toolCall, map[string]interface{}{"role": "tool", "tool_call_id": "call_1", "content": "Ritz, 300 EUR"}},
	}
	for _, history := range histories {
		body := map[string]interface{}{"model": "gpt-4o", "messages": history}
		if status := sendAgentJSON(t, "POST", baseURL+"/v1/chat/completions", body, map[string]string{"x-eval-run": run}); status != 200 {
			t.Fatalf("completion status %d", status)
		}
	}
}

func TestIntegration_AgentRunChecks(t *testing.T) {
	client := skipIfNoServer(t)
	baseURL := strings.TrimRight(os.Getenv("MOCKSERVER_URL"), "/")
	value := fmt.Sprintf("go-%d", time.Now().UnixNano())
	recordAgentRun(t, baseURL, value)
	run := &mockserver.AgentRun{Source: "header", Name: "x-eval-run", Value: value}

	verdict, err := client.VerifyAgentRun(mockserver.AgentRunCheck{Run: run, ExpectedTools: []mockserver.ExpectedTool{{Name: "search"}}})
	if err != nil {
		t.Fatalf("a run that called search must pass: %v", err)
	}
	if !verdict.Passed || verdict.Result != "PASS" {
		t.Fatalf("verdict %+v", verdict)
	}

	bookCheck := mockserver.AgentRunCheck{Run: run, ExpectedTools: []mockserver.ExpectedTool{{Name: "book"}}}
	missing, err := client.CheckAgentRun(bookCheck)
	if err != nil {
		t.Fatal(err)
	}
	if missing.Passed || len(missing.Problems) == 0 || missing.Problems[0].Kind != "MISSING_CALL" {
		t.Fatalf("want a MISSING_CALL problem, got %+v", missing)
	}

	noTools, err := client.CheckAgentRun(mockserver.AgentRunCheck{Run: run, Order: ptrTo("STRICT"), ExpectedTools: []mockserver.ExpectedTool{}})
	if err != nil {
		t.Fatal(err)
	}
	if noTools.Passed || noTools.Result != "FAIL" {
		t.Fatalf("STRICT with no expected tools must fail a run that called search, got %+v", noTools)
	}

	_, err = client.VerifyAgentRun(bookCheck)
	var verificationError *mockserver.VerificationError
	if !errors.As(err, &verificationError) || !strings.HasPrefix(err.Error(), "FAIL: ") || !strings.Contains(verificationError.Body, "MISSING_CALL") {
		t.Fatalf("want a *VerificationError, got %T: %v", err, err)
	}

	toolCall, err := client.CheckToolCall(mockserver.ToolCallCheck{Provider: ptrTo("OPENAI"), ToolName: "search", Run: run})
	if err != nil || !toolCall.Passed || toolCall.Result != "PASS" || !strings.HasPrefix(toolCall.Text, "PASS: ") {
		t.Fatalf("tool call %+v %v", toolCall, err)
	}
	maxCost := 0.05
	cost, err := client.CheckCostBudget(mockserver.CostBudgetCheck{Provider: ptrTo("OPENAI"), MaxCostUsd: &maxCost, Run: run})
	if err != nil || !cost.Passed || cost.Body["withinBudget"] != true {
		t.Fatalf("cost budget %+v %v", cost, err)
	}
	output, err := client.CheckStructuredOutput(mockserver.StructuredOutputCheck{Provider: ptrTo("OPENAI"),
		Schema: map[string]interface{}{"type": "object", "required": []string{"hotel"}}, Run: run})
	if err != nil || output.Body == nil {
		t.Fatalf("structured output %+v %v", output, err)
	}
	explained, err := client.ExplainAgentRun(mockserver.AgentRunExplainRequest{Provider: ptrTo("OPENAI"), Run: run})
	if err != nil || explained["toolCallSequence"] == nil {
		t.Fatalf("explain %v %v", explained, err)
	}
}
