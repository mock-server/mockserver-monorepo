package mockserver_test

import (
	"encoding/json"
	"errors"
	"net/http"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"

	mockserver "github.com/mock-server/mockserver-monorepo/mockserver-client-go/v9"
)

// A field the model does not know reaches MockServer, which refuses it and
// names it, rather than being dropped on the way.
func TestIntegration_UnknownFieldsReachTheServer(t *testing.T) {
	client := skipIfNoServer(t)

	dir := filepath.Join("..", "test-fixtures", "unknown-fields")
	data, err := os.ReadFile(filepath.Join(dir, "expected-problems.json"))
	if err != nil {
		t.Fatal(err)
	}
	var expected map[string][]string
	if err := json.Unmarshal(data, &expected); err != nil {
		t.Fatal(err)
	}
	if len(expected) < 5 {
		t.Fatalf("expected-problems.json lists %d fixtures, want at least 5", len(expected))
	}

	for name, wantPointers := range expected {
		t.Run(name, func(t *testing.T) {
			data, err := os.ReadFile(filepath.Join(dir, name))
			if err != nil {
				t.Fatal(err)
			}
			var expectation mockserver.Expectation
			if err := json.Unmarshal(data, &expectation); err != nil {
				t.Fatal(err)
			}
			_, err = client.Upsert(expectation)
			var serverErr *mockserver.ServerError
			if !errors.As(err, &serverErr) {
				t.Fatalf("Upsert returned %v, want a *ServerError", err)
			}
			if serverErr.Status != 400 || serverErr.Kind != "INVALID_EXPECTATION" {
				t.Fatalf("got %d %q, want 400 INVALID_EXPECTATION: %s", serverErr.Status, serverErr.Kind, serverErr.Body)
			}
			seen := map[string]bool{}
			hinted := false
			for _, problem := range serverErr.Problems {
				seen[problem.Pointer] = true
				if problem.Pointer == "/0/httpRequst" && strings.Contains(problem.Hint, `"httpRequest"`) {
					hinted = true
				}
			}
			var gotPointers []string
			for pointer := range seen {
				gotPointers = append(gotPointers, pointer)
			}
			sort.Strings(gotPointers)
			// Upsert sends a JSON array, so each pointer starts at its element
			var want []string
			for _, pointer := range wantPointers {
				want = append(want, "/0"+pointer)
			}
			sort.Strings(want)
			if !reflect.DeepEqual(gotPointers, want) {
				t.Fatalf("problem pointers %v, want %v: %s", gotPointers, want, serverErr.Body)
			}
			if name == "top_level_typo.json" && !hinted {
				t.Fatalf("no problem at /0/httpRequst suggests \"httpRequest\": %s", serverErr.Body)
			}
		})
	}
}

// An expectation read back from MockServer and sent again is still accepted.
func TestIntegration_RetrievedExpectationUpsertsAgain(t *testing.T) {
	client := skipIfNoServer(t)

	id := "unknown-fields-retrieved-and-resent"
	_, err := client.Upsert(mockserver.Expectation{
		ID:           id,
		HttpRequest:  mockserver.Request().Method("GET").Path("/unknown-fields/resent").Header("X-A", "1").BuildPtr(),
		HttpResponse: mockserver.Response().StatusCode(202).Body("resent").WithDelay("MILLISECONDS", 1).BuildPtr(),
		Times:        mockserver.Exactly(5),
		TimeToLive:   mockserver.TTL("MINUTES", 5),
	})
	if err != nil {
		t.Fatalf("Upsert failed: %v", err)
	}
	defer func() { _ = client.ClearByID(id, mockserver.ClearExpectations) }()

	retrieved, err := client.RetrieveActiveExpectationsByID(id)
	if err != nil || len(retrieved) != 1 {
		t.Fatalf("RetrieveActiveExpectationsByID = %v, %v; want one expectation", retrieved, err)
	}
	if _, err := client.Upsert(retrieved...); err != nil {
		t.Fatalf("sending the retrieved expectation back failed: %v", err)
	}
	again, err := client.RetrieveActiveExpectationsByID(id)
	if err != nil || len(again) != 1 || again[0].HttpResponse == nil || again[0].HttpResponse.StatusCode != 202 {
		t.Fatalf("after sending it back, RetrieveActiveExpectationsByID = %+v, %v", again, err)
	}
}

// matcherRequest sends a request carrying value in the given matcher field and returns its status.
func matcherRequest(t *testing.T, field, value string) int {
	t.Helper()
	base := strings.TrimRight(os.Getenv("MOCKSERVER_URL"), "/")
	path := "/strict/" + field
	if field == "pathParameters" {
		path += "/" + value
	}
	if field == "queryStringParameters" {
		path += "?X=" + value
	}
	request, err := http.NewRequest("GET", base+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	switch field {
	case "headers":
		request.Header.Set("X", value)
	case "cookies":
		request.Header.Set("Cookie", "X="+value)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	return response.StatusCode
}

var matcherFields = map[string]string{
	"headers":               `{"X":[%s]}`,
	"queryStringParameters": `{"X":[%s]}`,
	"pathParameters":        `{"X":[%s]}`,
	"cookies":               `{"X":%s}`,
}

// A matcher the Go model cannot hold in full, read from JSON and sent, still
// matches as written: a schema allowing only "a" does not match "zzz".
func TestIntegration_SchemaMatchersStayStrict(t *testing.T) {
	client := skipIfNoServer(t)
	for field, wrap := range matcherFields {
		t.Run(field, func(t *testing.T) {
			path := "/strict/" + field
			if field == "pathParameters" {
				path += "/{X}"
			}
			id := "unknown-fields-strict-" + field
			in := `{"id":"` + id + `","httpRequest":{"path":"` + path + `","` + field + `":` +
				strings.Replace(wrap, "%s", `{"schema":{"type":"string","pattern":"^a$"}}`, 1) +
				`},"httpResponse":{"statusCode":200,"body":"strict"}}`
			var expectation mockserver.Expectation
			if err := json.Unmarshal([]byte(in), &expectation); err != nil {
				t.Fatal(err)
			}
			if _, err := client.Upsert(expectation); err != nil {
				t.Fatalf("Upsert failed: %v", err)
			}
			defer func() { _ = client.ClearByID(id, mockserver.ClearExpectations) }()
			if status := matcherRequest(t, field, "zzz"); status != 404 {
				t.Fatalf("a schema allowing only \"a\" answered %d for \"zzz\", want 404", status)
			}
			if status := matcherRequest(t, field, "a"); status != 200 {
				t.Fatalf("a schema allowing only \"a\" answered %d for \"a\", want 200", status)
			}
		})
	}
}

// A typo inside a matcher object reaches MockServer, which refuses it.
func TestIntegration_MatcherTypoIsRefused(t *testing.T) {
	client := skipIfNoServer(t)
	for field, wrap := range matcherFields {
		t.Run(field, func(t *testing.T) {
			in := `{"httpRequest":{"path":"/typo","` + field + `":` + strings.Replace(wrap, "%s", `{"vaule":"a"}`, 1) +
				`},"httpResponse":{"statusCode":200}}`
			var expectation mockserver.Expectation
			if err := json.Unmarshal([]byte(in), &expectation); err != nil {
				t.Fatal(err)
			}
			_, err := client.Upsert(expectation)
			var serverErr *mockserver.ServerError
			if !errors.As(err, &serverErr) || serverErr.Status != 400 || serverErr.Kind != "INVALID_EXPECTATION" {
				t.Fatalf("Upsert returned %v, want 400 INVALID_EXPECTATION", err)
			}
			want := "/0/httpRequest/" + field + "/X/0/vaule"
			if field == "cookies" {
				want = "/0/httpRequest/cookies/X/vaule"
			}
			found := false
			for _, problem := range serverErr.Problems {
				found = found || problem.Pointer == want
			}
			if !found {
				t.Fatalf("no problem at %s: %s", want, serverErr.Body)
			}
		})
	}
}

// A request field in a form the Go model cannot hold, read from JSON and sent,
// and then retrieved and sent again, still matches as written. At HEAD such a
// path or method was sent as no matcher at all, which matches every request.
func TestIntegration_RequestObjectFormsStayStrict(t *testing.T) {
	client := skipIfNoServer(t)
	type probe struct {
		method, path, header string
		want                 int
	}
	for name, tc := range map[string]struct {
		request string
		probes  []probe
	}{
		"not path": {`"path":{"not":true,"value":"/r3/x"},"headers":{"X-R3":["not-path"]}`,
			[]probe{{"GET", "/r3/x", "not-path", 404}, {"GET", "/r3/y", "not-path", 200}}},
		"schema path": {`"path":{"schema":{"type":"string","enum":["/r3/a"]}},"headers":{"X-R3":["schema-path"]}`,
			[]probe{{"GET", "/r3/zzz", "schema-path", 404}, {"GET", "/r3/a", "schema-path", 200}}},
		"not method": {`"method":{"not":true,"value":"GET"},"path":"/r3/method"`,
			[]probe{{"GET", "/r3/method", "", 404}, {"POST", "/r3/method", "", 200}}},
		"schema method": {`"method":{"schema":{"type":"string","pattern":"^P"}},"path":"/r3/schema-method"`,
			[]probe{{"GET", "/r3/schema-method", "", 404}, {"PUT", "/r3/schema-method", "", 200}}},
		"list-form headers": {`"path":"/r3/list","headers":[{"name":"X-R3","values":["list"]}]`,
			[]probe{{"GET", "/r3/list", "other", 404}, {"GET", "/r3/list", "list", 200}}},
		"not path in anyOf": {`"anyOf":[{"path":{"not":true,"value":"/r3/any"},"headers":{"X-R3":["any"]}}]`,
			[]probe{{"GET", "/r3/any", "any", 404}, {"GET", "/r3/other", "any", 200}}},
	} {
		t.Run(name, func(t *testing.T) {
			id := "unknown-fields-r3-" + strings.ReplaceAll(name, " ", "-")
			var expectation mockserver.Expectation
			in := `{"id":"` + id + `","httpRequest":{` + tc.request + `},"httpResponse":{"statusCode":200}}`
			if err := json.Unmarshal([]byte(in), &expectation); err != nil {
				t.Fatal(err)
			}
			if _, err := client.Upsert(expectation); err != nil {
				t.Fatalf("Upsert failed: %v", err)
			}
			defer func() { _ = client.ClearByID(id, mockserver.ClearExpectations) }()
			check := func(when string) {
				for _, p := range tc.probes {
					if got := probeStatus(t, p.method, p.path, p.header); got != p.want {
						t.Fatalf("%s: %s %s (X-R3: %q) answered %d, want %d", when, p.method, p.path, p.header, got, p.want)
					}
				}
			}
			check("sent from JSON")
			retrieved, err := client.RetrieveActiveExpectationsByID(id)
			if err != nil || len(retrieved) != 1 {
				t.Fatalf("RetrieveActiveExpectationsByID = %v, %v; want one expectation", retrieved, err)
			}
			if _, err := client.Upsert(retrieved...); err != nil {
				t.Fatalf("sending the retrieved expectation back failed: %v", err)
			}
			check("retrieved and sent again")
		})
	}
}

func probeStatus(t *testing.T, method, path, header string) int {
	t.Helper()
	request, err := http.NewRequest(method, strings.TrimRight(os.Getenv("MOCKSERVER_URL"), "/")+path, nil)
	if err != nil {
		t.Fatal(err)
	}
	if header != "" {
		request.Header.Set("X-R3", header)
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	_ = response.Body.Close()
	return response.StatusCode
}
