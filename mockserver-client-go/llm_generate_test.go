package mockserver

import (
	"encoding/json"
	"reflect"
	"testing"
)

// generateSchemaJSON is a completion.generate block in the server schema's
// wire form (httpLlmResponse.json), with every property set.
const generateSchemaJSON = `{
	"outputTokens": {"median": 400, "sigma": 0.7, "min": 20},
	"tokensPerSecond": {"median": 60, "sigma": 0.3, "min": 5},
	"ttft": {"baseMs": 200, "msPerKiloInputTokens": 50, "jitter": 0.2},
	"seed": 42
}`

func decodeGeneric(t *testing.T, data []byte) interface{} {
	t.Helper()
	var v interface{}
	if err := json.Unmarshal(data, &v); err != nil {
		t.Fatalf("unmarshal %s: %v", data, err)
	}
	return v
}

func TestCompletionGenerate_BuilderSerialisesToSchemaForm(t *testing.T) {
	c := NewCompletion().WithGenerate(
		NewCompletionGeneration().
			WithOutputTokens(NewLogNormal().WithMedian(400).WithSigma(0.7).WithMin(20)).
			WithTokensPerSecond(NewLogNormal().WithMedian(60).WithSigma(0.3).WithMin(5)).
			WithTtft(NewTtft().WithBaseMs(200).WithMsPerKiloInputTokens(50).WithJitter(0.2)).
			WithSeed(42),
	)
	data, err := json.Marshal(c)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	want := decodeGeneric(t, []byte(`{"generate":`+generateSchemaJSON+`}`))
	if got := decodeGeneric(t, data); !reflect.DeepEqual(got, want) {
		t.Errorf("wire = %s, want %v", data, want)
	}
}

func TestCompletionGenerate_ZeroValuesAreKeptAndUnsetFieldsOmitted(t *testing.T) {
	c := NewCompletion().WithText("ignored").WithGenerate(
		NewCompletionGeneration().
			WithOutputTokens(NewLogNormal().WithMedian(10).WithSigma(0)).
			WithTtft(NewTtft().WithBaseMs(0)).
			WithSeed(0),
	)
	data, err := json.Marshal(c)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	want := decodeGeneric(t, []byte(`{"text":"ignored","generate":{"outputTokens":{"median":10,"sigma":0},"ttft":{"baseMs":0},"seed":0}}`))
	if got := decodeGeneric(t, data); !reflect.DeepEqual(got, want) {
		t.Errorf("wire = %s, want %v", data, want)
	}

	empty, err := json.Marshal(NewCompletion().WithText("x"))
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if string(empty) != `{"text":"x"}` {
		t.Errorf("unset generate must be omitted, got %s", empty)
	}
}

func TestCompletionGenerate_DeserialisesSchemaFormWithoutLoss(t *testing.T) {
	input := []byte(`{"text":"fallback","generate":` + generateSchemaJSON + `}`)
	var c Completion
	if err := json.Unmarshal(input, &c); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	g := c.Generate
	if g == nil || g.OutputTokens == nil || g.TokensPerSecond == nil || g.Ttft == nil || g.Seed == nil {
		t.Fatalf("generate not fully decoded: %+v", g)
	}
	if *g.OutputTokens.Median != 400 || *g.OutputTokens.Sigma != 0.7 || *g.OutputTokens.Min != 20 {
		t.Errorf("outputTokens = %+v", g.OutputTokens)
	}
	if *g.TokensPerSecond.Median != 60 || *g.TokensPerSecond.Sigma != 0.3 || *g.TokensPerSecond.Min != 5 {
		t.Errorf("tokensPerSecond = %+v", g.TokensPerSecond)
	}
	if *g.Ttft.BaseMs != 200 || *g.Ttft.MsPerKiloInputTokens != 50 || *g.Ttft.Jitter != 0.2 {
		t.Errorf("ttft = %+v", g.Ttft)
	}
	if *g.Seed != 42 {
		t.Errorf("seed = %d", *g.Seed)
	}

	out, err := json.Marshal(c)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	if got, want := decodeGeneric(t, out), decodeGeneric(t, input); !reflect.DeepEqual(got, want) {
		t.Errorf("round trip = %s, want %s", out, input)
	}
}

func TestCompletionGenerate_ExpectationRoundTrip(t *testing.T) {
	input := []byte(`{
		"httpRequest": {"method": "POST", "path": "/v1/messages"},
		"httpLlmResponse": {
			"provider": "ANTHROPIC",
			"completion": {"streaming": true, "generate": ` + generateSchemaJSON + `}
		}
	}`)
	var e Expectation
	if err := json.Unmarshal(input, &e); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	out, err := json.Marshal(e)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	got := decodeGeneric(t, out).(map[string]interface{})["httpLlmResponse"]
	want := decodeGeneric(t, input).(map[string]interface{})["httpLlmResponse"]
	if !reflect.DeepEqual(got, want) {
		t.Errorf("httpLlmResponse = %v, want %v", got, want)
	}
}

func TestCompletionGenerate_ValidationMirrorsJava(t *testing.T) {
	cases := map[string]func(){
		"median zero":            func() { NewLogNormal().WithMedian(0) },
		"median above max":       func() { NewLogNormal().WithMedian(100001) },
		"sigma negative":         func() { NewLogNormal().WithSigma(-0.1) },
		"min negative":           func() { NewLogNormal().WithMin(-1) },
		"min above max":          func() { NewLogNormal().WithMin(100001) },
		"baseMs negative":        func() { NewTtft().WithBaseMs(-1) },
		"baseMs above max":       func() { NewTtft().WithBaseMs(1000001) },
		"msPerKilo above max":    func() { NewTtft().WithMsPerKiloInputTokens(1000001) },
		"jitter above one":       func() { NewTtft().WithJitter(1.1) },
		"tokensPerSecond median": func() { NewCompletionGeneration().WithTokensPerSecond(NewLogNormal().WithMedian(10001)) },
		"tokensPerSecond min":    func() { NewCompletionGeneration().WithTokensPerSecond(NewLogNormal().WithMin(10001)) },
	}
	for name, fn := range cases {
		t.Run(name, func(t *testing.T) {
			defer func() {
				if recover() == nil {
					t.Errorf("expected panic")
				}
			}()
			fn()
		})
	}

	NewLogNormal().WithMedian(100000).WithSigma(0).WithMin(0)
	NewTtft().WithBaseMs(1000000).WithMsPerKiloInputTokens(0).WithJitter(1)
	NewCompletionGeneration().WithTokensPerSecond(NewLogNormal().WithMedian(10000).WithMin(10000))
}
