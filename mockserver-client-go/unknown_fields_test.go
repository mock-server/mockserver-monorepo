package mockserver

import (
	"bytes"
	"encoding/json"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strconv"
	"strings"
	"testing"
	"time"
)

const unknownFieldsDir = "../test-fixtures/unknown-fields"

// unknownFieldFixtures returns every expectation in test-fixtures/unknown-fields.
func unknownFieldFixtures(t *testing.T) map[string][]byte {
	t.Helper()
	files, err := filepath.Glob(filepath.Join(unknownFieldsDir, "*.json"))
	if err != nil {
		t.Fatal(err)
	}
	fixtures := map[string][]byte{}
	for _, file := range files {
		if filepath.Base(file) == "expected-problems.json" {
			continue
		}
		data, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		fixtures[filepath.Base(file)] = data
	}
	if len(fixtures) < 5 {
		t.Fatalf("found %d fixtures in %s, want at least 5", len(fixtures), unknownFieldsDir)
	}
	return fixtures
}

// expectedUnknownKeys maps each fixture to the unknown key pointers MockServer reports for it.
func expectedUnknownKeys(t *testing.T) map[string][]string {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(unknownFieldsDir, "expected-problems.json"))
	if err != nil {
		t.Fatal(err)
	}
	var problems map[string][]string
	if err := json.Unmarshal(data, &problems); err != nil {
		t.Fatal(err)
	}
	return problems
}

func roundTripExpectation(t *testing.T, data []byte) []byte {
	t.Helper()
	var expectation Expectation
	if err := json.Unmarshal(data, &expectation); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}
	out, err := json.Marshal(expectation)
	if err != nil {
		t.Fatalf("marshal: %v", err)
	}
	return out
}

func decodeKeepingNumbers(t *testing.T, data []byte) interface{} {
	t.Helper()
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	var value interface{}
	if err := decoder.Decode(&value); err != nil {
		t.Fatalf("decode %s: %v", data, err)
	}
	return value
}

// objectKeys returns the keys of every object in data, by JSON pointer, in the
// order written, duplicates included.
func objectKeys(t *testing.T, data []byte) map[string][]string {
	t.Helper()
	keys := map[string][]string{}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	var walk func(pointer string)
	walk = func(pointer string) {
		token, err := decoder.Token()
		if err != nil {
			t.Fatal(err)
		}
		switch token {
		case json.Delim('{'):
			keys[pointer] = []string{}
			for decoder.More() {
				key, err := decoder.Token()
				if err != nil {
					t.Fatal(err)
				}
				keys[pointer] = append(keys[pointer], key.(string))
				walk(pointer + "/" + key.(string))
			}
			_, _ = decoder.Token()
		case json.Delim('['):
			for index := 0; decoder.More(); index++ {
				walk(pointer + "/" + strconv.Itoa(index))
			}
			_, _ = decoder.Token()
		}
	}
	walk("")
	return keys
}

func TestUnknownFieldsFixturesRoundTrip(t *testing.T) {
	problems := expectedUnknownKeys(t)
	for name, data := range unknownFieldFixtures(t) {
		t.Run(name, func(t *testing.T) {
			out := roundTripExpectation(t, data)

			// every key kept, none added, every number with its exact text
			if want, got := decodeKeepingNumbers(t, data), decodeKeepingNumbers(t, out); !reflect.DeepEqual(want, got) {
				t.Fatalf("round trip changed the expectation\n in: %s\nout: %s", compact(t, data), out)
			}

			// no key sent twice
			written := objectKeys(t, out)
			for pointer, keys := range written {
				seen := map[string]bool{}
				for _, key := range keys {
					if seen[key] {
						t.Errorf("%q is sent twice at %q: %s", key, pointer, out)
					}
					seen[key] = true
				}
			}

			// the unknown keys of one object keep their written order, after the known ones
			read := objectKeys(t, data)
			unknownByParent := map[string]map[string]bool{}
			for _, pointer := range problems[name] {
				cut := strings.LastIndex(pointer, "/")
				parent := pointer[:cut]
				if unknownByParent[parent] == nil {
					unknownByParent[parent] = map[string]bool{}
				}
				unknownByParent[parent][pointer[cut+1:]] = true
			}
			if len(unknownByParent) == 0 {
				t.Fatalf("expected-problems.json lists no problem for %s", name)
			}
			for parent, unknown := range unknownByParent {
				var wantOrder, gotOrder []string
				for _, key := range read[parent] {
					if unknown[key] {
						wantOrder = append(wantOrder, key)
					}
				}
				keys := written[parent]
				if len(keys) < len(wantOrder) {
					t.Fatalf("object %q lost keys: %v", parent, keys)
				}
				gotOrder = keys[len(keys)-len(wantOrder):]
				if !reflect.DeepEqual(wantOrder, gotOrder) {
					t.Errorf("object %q ends with %v, want the unknown keys %v in written order (all keys: %v)", parent, gotOrder, wantOrder, keys)
				}
			}
		})
	}
}

func TestUnknownFieldsKeepExactNumberText(t *testing.T) {
	data := unknownFieldFixtures(t)["numbers.json"]
	out := string(roundTripExpectation(t, data))
	for _, number := range []string{
		"9007199254740993", "18446744073709551615", "-9223372036854775808",
		"123456789012345678901234567890", "0.1000000000000000055511151231257827", "1.5e300",
	} {
		if !strings.Contains(out, ":"+number) {
			t.Errorf("%s is not sent as written: %s", number, out)
		}
	}
}

func TestUnknownFieldsTypedValueWins(t *testing.T) {
	// only this package can fill the unknown members, so a clash can only come
	// from here; the typed field must still win and the key go out once
	times := Times{RemainingTimes: 2, unknown: `"remainingTimes":9,"unlimited":true,"timesExtra":1`}
	out, err := json.Marshal(times)
	if err != nil {
		t.Fatal(err)
	}
	if want := `{"remainingTimes":2,"unlimited":false,"timesExtra":1}`; string(out) != want {
		t.Fatalf("got %s, want %s", out, want)
	}

	request := HttpRequest{Path: "/typed", unknown: `"path":"/unknown","pathExtra":1`}
	out, err = json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	if want := `{"path":"/typed","pathExtra":1}`; string(out) != want {
		t.Fatalf("got %s, want %s", out, want)
	}
}

// decodeTimes decodes times through an Expectation, the way the client reads it.
func decodeTimes(t *testing.T, expectation *Expectation, times string) string {
	t.Helper()
	if err := json.Unmarshal([]byte(`{"times":`+times+`}`), expectation); err != nil {
		t.Fatal(err)
	}
	out, err := json.Marshal(expectation.Times)
	if err != nil {
		t.Fatal(err)
	}
	return string(out)
}

func TestUnknownFieldsMatchLikeEncodingJSON(t *testing.T) {
	// a key encoding/json decodes into a field case-insensitively, or through an
	// escape, is that field and is not kept a second time
	var expectation Expectation
	if got, want := decodeTimes(t, &expectation, `{"REMAININGTIMES":3,"unlimit\u0065d":true,"other":1}`),
		`{"remainingTimes":3,"unlimited":true,"other":1}`; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}

	// of two equal unknown keys encoding/json would keep the last, so this does too
	if got, want := decodeTimes(t, &expectation, `{"x":1,"unlimited":false,"x":2}`),
		`{"remainingTimes":3,"unlimited":false,"x":2}`; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}

	// decoding again replaces the unknown members rather than adding to them
	if got, want := decodeTimes(t, &expectation, `{"unlimited":true}`),
		`{"remainingTimes":3,"unlimited":true}`; got != want {
		t.Fatalf("got %s, want %s", got, want)
	}
}

func TestUnknownFieldsLeaveTheDecodeAsItWas(t *testing.T) {
	// a type error inside a nested object is still returned, and the fields
	// after it still decode, as they did before unknown members were kept
	var expectation Expectation
	err := json.Unmarshal([]byte(`{"times":{"remainingTimes":"x","timesExtra":1},"httpResponse":{"statusCode":201},"id":"after"}`), &expectation)
	if err == nil {
		t.Fatal("a string remainingTimes decoded without an error")
	}
	if expectation.HttpResponse == nil || expectation.HttpResponse.StatusCode != 201 || expectation.ID != "after" {
		t.Fatalf("the fields after the type error did not decode: %+v", expectation)
	}
}

func TestUnknownFieldsKeepModelsComparable(t *testing.T) {
	var a, b Expectation
	decodeTimes(t, &a, `{"remainingTimes":1,"extra":[1]}`)
	decodeTimes(t, &b, `{"remainingTimes":1, "extra" : [ 1 ]}`)
	if *a.Times != *b.Times {
		t.Fatalf("%#v != %#v", *a.Times, *b.Times)
	}
	if *a.Times == (Times{RemainingTimes: 1}) {
		t.Fatal("a decoded Times with an unknown member equals one without")
	}
	if (MatcherValue{Value: "x"}) != Literal("x") {
		t.Fatal("MatcherValue is no longer comparable by value")
	}
}

// matcherForms are matcher values the typed model cannot hold in full. Each
// must go back as it came, never as "" or as a matcher for any value.
var matcherForms = map[string]string{
	"schema":         `{"schema":{"type":"string","pattern":"^a$"}}`,
	"typo":           `{"vaule":"a"}`,
	"schemaWithNot":  `{"not":true,"schema":{"type":"string"}}`,
	"parameterStyle": `{"value":"a","parameterStyle":"FORM_EXPLODED"}`,
	"schemaType":     `{"value":"1","schemaType":"INTEGER"}`,
	"dateTime":       `{"after":"now -1 hours","zone":"UTC","dateExtra":true}`,
	"explicitFalse":  `{"not":false,"optional":false,"value":"","schema":{"type":"string"}}`,
}

func TestUnknownFieldsMatcherValuesGoBackAsTheyCame(t *testing.T) {
	for form, value := range matcherForms {
		for field, wrap := range map[string]string{
			"headers":               `{"X":[%s],"Y":["plain"]}`,
			"queryStringParameters": `{"X":[%s],"Y":["plain"]}`,
			"pathParameters":        `{"X":[%s],"Y":["plain"]}`,
			"cookies":               `{"X":%s,"Y":"plain"}`,
		} {
			t.Run(form+"/"+field, func(t *testing.T) {
				in := `{"httpRequest":{"path":"/m","` + field + `":` + strings.Replace(wrap, "%s", value, 1) + `}}`
				out := roundTripExpectation(t, []byte(in))
				if want, got := decodeKeepingNumbers(t, []byte(in)), decodeKeepingNumbers(t, out); !reflect.DeepEqual(want, got) {
					t.Fatalf("the matcher changed\n in: %s\nout: %s", in, out)
				}
			})
		}
	}
}

func TestUnknownFieldsPlainEntriesAddedAfterDecodeAreSent(t *testing.T) {
	var request HttpRequest
	in := `{"headers":{"X":[{"schema":{"type":"string"}}]},"queryStringParameters":{"q":[{"vaule":"a"}]},` +
		`"cookies":{"c":{"schema":{"type":"string"}}},"pathParameters":{"p":[{"schema":{"type":"string"}}]}}`
	if err := json.Unmarshal([]byte(in), &request); err != nil {
		t.Fatal(err)
	}
	// the plain maps are usable, and what is added to them is sent
	request.Headers["Z"] = []string{"!z"}
	request.QueryStringParams["r"] = []string{"b"}
	request.Cookies["d"] = "e"
	request.PathParametersList["o"] = []string{"f"}
	out, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	want := `{"headers":{"X":[{"schema":{"type":"string"}}],"Z":["!z"]},` +
		`"queryStringParameters":{"q":[{"vaule":"a"}],"r":["b"]},` +
		`"cookies":{"c":{"schema":{"type":"string"}},"d":"e"},` +
		`"pathParameters":{"o":["f"],"p":[{"schema":{"type":"string"}}]}}`
	if string(out) != want {
		t.Fatalf("got  %s\nwant %s", out, want)
	}

	// a name set in both maps with different meanings is an error, not a silent choice
	request.Headers["X"] = []string{"other"}
	if _, err := json.Marshal(request); err == nil || !strings.Contains(err.Error(), `header "X"`) {
		t.Fatalf("a header set two ways marshalled without a clear error: %v", err)
	}
}

func TestUnknownFieldsBuilderPlainSettersKeepMatchersInStep(t *testing.T) {
	// a plain setter after a matcher setter is sent, not silently replaced
	request := Request().HeaderMatcher("A", Literal("!a")).Header("B", "b").Header("A", "a2").
		CookieMatcher("c", Literal("?c")).Cookie("d", "e").Build()
	out, err := json.Marshal(request)
	if err != nil {
		t.Fatal(err)
	}
	if want := `{"headers":{"A":["a2"],"B":["b"]},"cookies":{"c":{"not":false,"value":"?c"},"d":"e"}}`; string(out) != want {
		t.Fatalf("got  %s\nwant %s", out, want)
	}

	// and a matcher setter after a plain setter replaces it, as before
	request = Request().Header("X", "a").HeaderMatcher("X", Literal("!x")).Cookie("c", "a").CookieMatcher("c", Literal("!c")).Build()
	if out, err = json.Marshal(request); err != nil {
		t.Fatal(err)
	}
	if want := `{"headers":{"X":[{"not":false,"value":"!x"}]},"cookies":{"c":{"not":false,"value":"!c"}}}`; string(out) != want {
		t.Fatalf("got  %s\nwant %s", out, want)
	}
}

func TestUnknownFieldsInOpenAPIExpectation(t *testing.T) {
	in := `{"specUrlOrPayload":"spec.json","specKye":"typo","specKey":"k"}`
	var expectation OpenAPIExpectation
	if err := json.Unmarshal([]byte(in), &expectation); err != nil {
		t.Fatal(err)
	}
	out, err := json.Marshal(expectation)
	if err != nil {
		t.Fatal(err)
	}
	if want := `{"specUrlOrPayload":"spec.json","specKey":"k","specKye":"typo"}`; string(out) != want {
		t.Fatalf("got %s, want %s", out, want)
	}
}

func TestUnknownFieldsInMatcherValues(t *testing.T) {
	in := `{"httpRequest":{"headers":{"X-A":[{"not":false,"value":"a","matcherExtra":1}],"X-B":["b"]},` +
		`"queryStringParameters":{"q":[{"after":"now","zone":"UTC","dateExtra":true}]},` +
		`"cookies":{"c":{"not":true,"value":"v","cookieExtra":"y"}}}}`
	out := roundTripExpectation(t, []byte(in))
	if want, got := decodeKeepingNumbers(t, []byte(in)), decodeKeepingNumbers(t, out); !reflect.DeepEqual(want, got) {
		t.Fatalf("round trip changed the matchers\n in: %s\nout: %s", in, out)
	}
}

// forwardCallbackReply sends raw to a forward-callback handler over a stub
// WebSocket and returns the request JSON the client sends back.
func forwardCallbackReply(t *testing.T, raw string, handler ObjectForwardCallback) string {
	t.Helper()
	ws := newBreakpointWSClient()
	ws.objectForwardHandler = handler
	sent, cleanup := captureWS(t, ws)
	defer cleanup()
	ws.handleRequest(raw)
	select {
	case msg := <-sent:
		var env wsEnvelope
		if err := json.Unmarshal([]byte(msg), &env); err != nil {
			t.Fatal(err)
		}
		return env.Value
	case <-time.After(2 * time.Second):
		t.Fatal("no reply from the forward callback")
	}
	return ""
}

func TestUnknownFieldsSurviveTheForwardCallback(t *testing.T) {
	raw := `{"method":"GET","path":"/forwarded","zulu":9007199254740993,` +
		`"headers":{"WebSocketCorrelationId":["corr-1"],"X":[{"schema":{"type":"string","pattern":"^a$"}}]},` +
		`"socketAddress":{"host":"example.com","port":443,"socketExtra":1.5e300},"alpha":{"b":2,"a":1}}`

	// the handler changes the request: the unknown members still go out as written
	edited := forwardCallbackReply(t, raw, func(request *HttpRequest) *HttpRequest {
		request.Path = "/changed"
		request.Headers["Y"] = []string{"added"}
		return request
	})
	for _, want := range []string{
		`"path":"/changed"`, `"zulu":9007199254740993,"alpha":{"b":2,"a":1}`, `"socketExtra":1.5e300`,
		`"X":[{"schema":{"type":"string","pattern":"^a$"}}]`, `"Y":["added"]`, `"WebSocketCorrelationId":["corr-1"]`,
	} {
		if !strings.Contains(edited, want) {
			t.Errorf("the forwarded request lacks %s: %s", want, edited)
		}
	}

	// the handler returns nil: the request goes back exactly as it came
	unchanged := forwardCallbackReply(t, raw, func(*HttpRequest) *HttpRequest { return nil })
	if unchanged != raw {
		t.Errorf("the request was not forwarded unchanged\n got: %s\nwant: %s", unchanged, raw)
	}
}

func TestUnknownFieldsInTheResponseCallbackRequest(t *testing.T) {
	ws := newBreakpointWSClient()
	var seen *HttpRequest
	ws.objectResponseHandler = func(request *HttpRequest) *HttpResponse {
		seen = request
		return Response().StatusCode(200).Header("H", "v").BuildPtr()
	}
	sent, cleanup := captureWS(t, ws)
	defer cleanup()
	ws.handleRequest(`{"path":"/r","headers":{"WebSocketCorrelationId":["corr-2"]},"requestExtra":123456789012345678901234567890}`)
	select {
	case msg := <-sent:
		var env wsEnvelope
		if err := json.Unmarshal([]byte(msg), &env); err != nil {
			t.Fatal(err)
		}
		if want := `{"statusCode":200,"headers":{"H":["v"],"WebSocketCorrelationId":["corr-2"]}}`; env.Value != want {
			t.Errorf("reply %s, want %s", env.Value, want)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("no reply from the response callback")
	}
	if out, _ := json.Marshal(seen); !strings.Contains(string(out), `"requestExtra":123456789012345678901234567890`) {
		t.Errorf("the handler's request lost its unknown member: %s", out)
	}
}

func TestUnknownFieldsOnEveryModelType(t *testing.T) {
	// every struct reachable from the types a caller reads and sends keeps its
	// unknown members; DateTimeMatcher is not a JSON object of its own
	roots := []reflect.Type{
		reflect.TypeOf(Expectation{}), reflect.TypeOf(OpenAPIExpectation{}),
		reflect.TypeOf(HttpRequest{}), reflect.TypeOf(HttpResponse{}),
	}
	seen := map[reflect.Type]bool{}
	var missing []string
	var walk func(reflect.Type)
	walk = func(rt reflect.Type) {
		for rt.Kind() == reflect.Ptr || rt.Kind() == reflect.Slice || rt.Kind() == reflect.Map {
			rt = rt.Elem()
		}
		if rt.Kind() != reflect.Struct || seen[rt] || rt.PkgPath() != roots[0].PkgPath() {
			return
		}
		seen[rt] = true
		field, ok := rt.FieldByName("unknown")
		keeps := ok && field.Type == reflect.TypeOf(unknownFields("")) &&
			rt.Implements(reflect.TypeOf((*json.Marshaler)(nil)).Elem()) &&
			reflect.PointerTo(rt).Implements(unknownHolderType)
		if !keeps && rt != reflect.TypeOf(DateTimeMatcher{}) {
			missing = append(missing, rt.Name())
		}
		for i := 0; i < rt.NumField(); i++ {
			walk(rt.Field(i).Type)
		}
	}
	for _, root := range roots {
		walk(root)
	}
	sort.Strings(missing)
	if len(missing) > 0 {
		t.Fatalf("these model types drop unknown members: %v", missing)
	}
}

func compact(t *testing.T, data []byte) string {
	t.Helper()
	var buf bytes.Buffer
	if err := json.Compact(&buf, data); err != nil {
		t.Fatal(err)
	}
	return buf.String()
}

// Request fields whose JSON can take a form the Go field cannot hold. Each
// must go back as it came: at HEAD the path and method forms went back as no
// matcher at all, which matches every path or method.
var requestObjectForms = map[string]string{
	"path/not":                    `"path":{"not":true,"value":"/x"}`,
	"path/schema":                 `"path":{"schema":{"type":"string","enum":["/a"]}}`,
	"path/optional":               `"path":{"optional":true,"value":"/x"}`,
	"path/number":                 `"path":5`,
	"method/not":                  `"method":{"not":true,"value":"GET"}`,
	"method/schema":               `"method":{"schema":{"type":"string","pattern":"^P"}}`,
	"clientIp/not":                `"clientIp":{"not":true,"value":"10.0.0.1"}`,
	"jwt/issuer":                  `"jwt":{"issuer":{"schema":{"type":"string"}},"scheme":"Bearer"}`,
	"jwt/audience":                `"jwt":{"audience":{"not":true,"value":"a"}}`,
	"jwt/algorithm":               `"jwt":{"algorithm":{"schema":{"enum":["RS256"]}}}`,
	"jwt/claims":                  `"jwt":{"claims":{"sub":{"not":true,"value":"a"},"iss":"i"}}`,
	"headers/list":                `"headers":[{"name":"X","values":["a"]}]`,
	"headers/string":              `"headers":{"X":"a","Y":["b"]}`,
	"queryStringParameters/list":  `"queryStringParameters":[{"name":{"schema":{"type":"string"}},"values":["a"]}]`,
	"queryStringParameters/style": `"queryStringParameters":{"q":{"parameterStyle":"FORM_EXPLODED","values":["a"]}}`,
	"pathParameters/style":        `"pathParameters":{"p":{"parameterStyle":"MATRIX","values":[{"schema":{"type":"integer"}}]}}`,
	"cookies/list":                `"cookies":[{"name":"c","value":{"schema":{"type":"string"}}}]`,
	"body/not":                    `"body":{"not":true,"type":"STRING","string":"x"}`,
	"body/jsonSchema":             `"body":{"type":"JSON_SCHEMA","jsonSchema":{"type":"object","required":["id"]}}`,
	"clientCertificate/schema":    `"clientCertificate":{"subject":{"schema":{"type":"string"}},"issuer":{"not":true,"value":"CN=x"}}`,
	"socketAddress":               `"socketAddress":{"host":"h","port":1,"scheme":"HTTPS"}`,
}

// The places a request matcher can sit in an expectation.
var requestNestings = map[string]string{
	"top":     `{"httpRequest":{%s},"httpResponse":{"statusCode":201}}`,
	"not":     `{"httpRequest":{"not":true,%s}}`,
	"if":      `{"httpRequest":{"if":{%s},"then":{%s},"else":{%s}}}`,
	"anyOf":   `{"httpRequest":{"anyOf":[{%s},{"path":"/b"},{%s}]}}`,
	"nested":  `{"httpRequest":{"if":{"anyOf":[{%s}]},"then":{"not":true,%s}}}`,
	"forward": `{"httpRequest":{"path":"/f"},"httpOverrideForwardedRequest":{"requestOverride":{%s},"requestModifier":{"path":{"regex":"a","substitution":"b"}}}}`,
}

func TestUnknownFieldsRequestObjectFormsGoBackAsTheyCame(t *testing.T) {
	for form, member := range requestObjectForms {
		for nesting, wrap := range requestNestings {
			t.Run(form+"/"+nesting, func(t *testing.T) {
				in := strings.ReplaceAll(wrap, "%s", member)
				out := roundTripExpectation(t, []byte(in))
				if want, got := decodeKeepingNumbers(t, []byte(in)), decodeKeepingNumbers(t, out); !reflect.DeepEqual(want, got) {
					t.Fatalf("the matcher changed\n in: %s\nout: %s", in, out)
				}
			})
		}
	}
}

func TestUnknownFieldsRequestObjectFormsYieldToTypedValues(t *testing.T) {
	for _, tc := range []struct {
		name, in string
		set      func(r *HttpRequest)
		want     string
	}{
		{"path", `{"path":{"not":true,"value":"/x"}}`, func(r *HttpRequest) { r.Path = "/y" }, `{"path":"/y"}`},
		{"path in another case", `{"Path":{"not":true,"value":"/x"}}`, func(r *HttpRequest) { r.Path = "/y" }, `{"path":"/y"}`},
		{"method", `{"method":{"schema":{"type":"string"}},"path":"/a"}`, func(r *HttpRequest) { r.Method = "GET" }, `{"method":"GET","path":"/a"}`},
		{"clientIp", `{"clientIp":{"not":true,"value":"10.0.0.1"}}`, func(r *HttpRequest) { r.ClientIP = "10.0.0.2" }, `{"clientIp":"10.0.0.2"}`},
		{"jwt issuer", `{"jwt":{"issuer":{"schema":{}},"scheme":"Bearer"}}`, func(r *HttpRequest) { r.JWT.Issuer = "i" }, `{"jwt":{"issuer":"i","scheme":"Bearer"}}`},
		{"jwt claims", `{"jwt":{"claims":{"sub":{"not":true,"value":"a"}}}}`, func(r *HttpRequest) { r.JWT.Claim("sub", "b") }, `{"jwt":{"claims":{"sub":"b"}}}`},
		{"headers", `{"headers":[{"name":"X","values":["a"]}]}`, func(r *HttpRequest) { r.Headers = map[string][]string{"Y": {"b"}} }, `{"headers":{"Y":["b"]}}`},
		{"later string member", `{"path":{"not":true,"value":"/x"},"path":"/z"}`, func(r *HttpRequest) {}, `{"path":"/z"}`},
		{"later string member, then cleared", `{"path":{"not":true,"value":"/x"},"path":"/z"}`, func(r *HttpRequest) { r.Path = "" }, `{}`},
		{"later object member", `{"path":"/z","path":{"not":true,"value":"/x"}}`, func(r *HttpRequest) {}, `{"path":{"not":true,"value":"/x"}}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var r HttpRequest
			if err := json.Unmarshal([]byte(tc.in), &r); err != nil {
				t.Fatal(err)
			}
			tc.set(&r)
			out, err := json.Marshal(r)
			if err != nil {
				t.Fatal(err)
			}
			if string(out) != tc.want {
				t.Fatalf("got %s, want %s", out, tc.want)
			}
		})
	}
}

func TestUnknownFieldsRequestClearKept(t *testing.T) {
	for _, tc := range []struct {
		name, in string
		set      func(r *HttpRequest)
		want     string
	}{
		{"empty typed value keeps the kept path", `{"path":{"not":true,"value":"/x"}}`, func(r *HttpRequest) { r.Path = "" }, `{"path":{"not":true,"value":"/x"}}`},
		{"path", `{"path":{"not":true,"value":"/x"},"method":"GET"}`, func(r *HttpRequest) { r.ClearKept("path") }, `{"method":"GET"}`},
		{"name in another case", `{"path":{"not":true,"value":"/x"}}`, func(r *HttpRequest) { r.ClearKept("PATH") }, `{}`},
		{"list-form headers", `{"headers":[{"name":"X","values":["a"]}],"path":"/a"}`, func(r *HttpRequest) { r.ClearKept("headers") }, `{"path":"/a"}`},
		{"a typo", `{"pth":"/a","httpRequst":{}}`, func(r *HttpRequest) { r.ClearKept("pth") }, `{"httpRequst":{}}`},
		{"several", `{"path":{"schema":{}},"method":{"schema":{}},"clientIp":{"not":true,"value":"1.2.3.4"}}`, func(r *HttpRequest) { r.ClearKept("path", "clientIp") }, `{"method":{"schema":{}}}`},
		{"jwt issuer", `{"jwt":{"issuer":{"schema":{}},"scheme":"Bearer"}}`, func(r *HttpRequest) { r.JWT.ClearKept("issuer") }, `{"jwt":{"scheme":"Bearer"}}`},
		{"nothing kept", `{"path":"/a"}`, func(r *HttpRequest) { r.ClearKept("path") }, `{"path":"/a"}`},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var r HttpRequest
			if err := json.Unmarshal([]byte(tc.in), &r); err != nil {
				t.Fatal(err)
			}
			tc.set(&r)
			out, err := json.Marshal(r)
			if err != nil {
				t.Fatal(err)
			}
			if string(out) != tc.want {
				t.Fatalf("got %s, want %s", out, tc.want)
			}
		})
	}
}

func TestUnknownFieldsRequestObjectFormsHideNoOtherMismatch(t *testing.T) {
	for _, in := range []string{
		`{"path":{"not":true,"value":"/x"},"secure":"yes"}`,
		`{"method":{"not":true,"value":"GET"},"keepAlive":3}`,
		`{"jwt":{"issuer":{"schema":{}},"header":5}}`,
		`{"path":"/x","headers":5}`,
		`{"path":"/x","cookies":{"c":5}}`,
	} {
		var r HttpRequest
		if err := json.Unmarshal([]byte(in), &r); err == nil {
			t.Errorf("decoding %s returned no error", in)
		}
	}
}
