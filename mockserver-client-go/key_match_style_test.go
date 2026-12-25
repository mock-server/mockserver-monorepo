package mockserver

import (
	"encoding/json"
	"reflect"
	"testing"
)

// The shape a MockServer returns from retrieveActiveExpectations when a header
// or query matcher uses keyMatchStyle: the style is a string entry inside the
// object form, beside the name -> [values] entries.
const retrievedKeyMatchStyleList = `[ {
  "httpRequest" : {
    "path" : "/k/{id}",
    "pathParameters" : { "keyMatchStyle" : "MATCHING_KEY", "id" : [ "[0-9]+" ] },
    "queryStringParameters" : { "keyMatchStyle" : "MATCHING_KEY", "q" : [ "1" ] },
    "headers" : { "keyMatchStyle" : "MATCHING_KEY", "X-A" : [ "b" ] }
  },
  "httpResponse" : { "body" : "ok" }
}, {
  "httpRequest" : { "path" : "/plain" },
  "httpResponse" : { "body" : "plain" }
} ]`

func TestKeyMatchStyle_RetrievedListDecodes(t *testing.T) {
	var list []Expectation
	if err := json.Unmarshal([]byte(retrievedKeyMatchStyleList), &list); err != nil {
		t.Fatalf("one keyMatchStyle expectation must not fail the whole list: %v", err)
	}
	if len(list) != 2 {
		t.Fatalf("expected 2 expectations, got %d", len(list))
	}
	req := list[0].HttpRequest
	if req.HeaderKeyMatchStyle != KeyMatchStyleMatchingKey ||
		req.QueryStringParameterKeyMatchStyle != KeyMatchStyleMatchingKey ||
		req.PathParameterKeyMatchStyle != KeyMatchStyleMatchingKey {
		t.Errorf("styles not decoded: %+v", req)
	}
	if !reflect.DeepEqual(req.Headers, map[string][]string{"X-A": {"b"}}) {
		t.Errorf("keyMatchStyle must not be read as a header name, got %v", req.Headers)
	}
	if !reflect.DeepEqual(req.QueryStringParams, map[string][]string{"q": {"1"}}) {
		t.Errorf("keyMatchStyle must not be read as a query parameter name, got %v", req.QueryStringParams)
	}
	if !reflect.DeepEqual(req.PathParametersList, map[string][]string{"id": {"[0-9]+"}}) {
		t.Errorf("keyMatchStyle must not be read as a path parameter name, got %v", req.PathParametersList)
	}
}

func TestKeyMatchStyle_RetrievedListReMarshalsStyleAsString(t *testing.T) {
	var list []Expectation
	if err := json.Unmarshal([]byte(retrievedKeyMatchStyleList), &list); err != nil {
		t.Fatal(err)
	}
	m := requestJSON(t, *list[0].HttpRequest)
	for _, field := range []string{"headers", "queryStringParameters", "pathParameters"} {
		obj := m[field].(map[string]interface{})
		if obj["keyMatchStyle"] != "MATCHING_KEY" {
			t.Errorf("%s.keyMatchStyle must re-send as the string MATCHING_KEY, got %#v", field, obj["keyMatchStyle"])
		}
	}
}

func TestKeyMatchStyle_BuilderEmitsStyleBesideEntries(t *testing.T) {
	req := Request().Path("/k/{id}").
		Header("X-A", "b").HeaderKeyMatchStyle(KeyMatchStyleMatchingKey).
		QueryStringParameterMatcher("q", Literal("!1")).QueryStringParameterKeyMatchStyle(KeyMatchStyleSubSet).
		PathParameterKeyMatchStyle(KeyMatchStyleMatchingKey).
		Build()
	m := requestJSON(t, req)

	headers := m["headers"].(map[string]interface{})
	if headers["keyMatchStyle"] != "MATCHING_KEY" || !reflect.DeepEqual(headers["X-A"], []interface{}{"b"}) {
		t.Errorf("unexpected headers: %v", headers)
	}
	query := m["queryStringParameters"].(map[string]interface{})
	if query["keyMatchStyle"] != "SUB_SET" {
		t.Errorf("unexpected query keyMatchStyle: %v", query)
	}
	if _, ok := query["q"].([]interface{})[0].(map[string]interface{}); !ok {
		t.Errorf("a matcher value must keep its object form beside the style, got %v", query["q"])
	}
	// a style with no entries is still sent, as the schema allows
	if !reflect.DeepEqual(m["pathParameters"], map[string]interface{}{"keyMatchStyle": "MATCHING_KEY"}) {
		t.Errorf("unexpected pathParameters: %v", m["pathParameters"])
	}
}

func TestKeyMatchStyle_UnsetLeavesWireUnchanged(t *testing.T) {
	m := requestJSON(t, Request().Path("/p").Header("X-A", "b").QueryStringParameter("q", "1").Build())
	if !reflect.DeepEqual(m["headers"], map[string]interface{}{"X-A": []interface{}{"b"}}) {
		t.Errorf("unexpected headers: %v", m["headers"])
	}
	if !reflect.DeepEqual(m["queryStringParameters"], map[string]interface{}{"q": []interface{}{"1"}}) {
		t.Errorf("unexpected query: %v", m["queryStringParameters"])
	}
	if _, ok := m["pathParameters"]; ok {
		t.Errorf("pathParameters must stay omitted, got %v", m["pathParameters"])
	}
}

func TestConnectionOptions_ChunkDelayRoundTrips(t *testing.T) {
	in := `{"chunkSize":8,"chunkDelay":{"timeUnit":"MILLISECONDS","value":5},"closeSocketDelay":{"timeUnit":"MILLISECONDS","value":20}}`
	var opts ConnectionOptions
	if err := json.Unmarshal([]byte(in), &opts); err != nil {
		t.Fatal(err)
	}
	if opts.ChunkDelay == nil || opts.ChunkDelay.Value != 5 || opts.ChunkDelay.TimeUnit != "MILLISECONDS" {
		t.Fatalf("chunkDelay not decoded: %+v", opts.ChunkDelay)
	}
	out, err := json.Marshal(opts)
	if err != nil {
		t.Fatal(err)
	}
	var got, want map[string]interface{}
	_ = json.Unmarshal(out, &got)
	_ = json.Unmarshal([]byte(in), &want)
	if !reflect.DeepEqual(got, want) {
		t.Errorf("round trip changed connectionOptions:\n got %s\nwant %s", out, in)
	}
}

func requestJSON(t *testing.T, req HttpRequest) map[string]interface{} {
	t.Helper()
	data, err := json.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	var m map[string]interface{}
	if err := json.Unmarshal(data, &m); err != nil {
		t.Fatal(err)
	}
	return m
}
