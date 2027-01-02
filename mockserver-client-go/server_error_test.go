package mockserver

import (
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"strings"
	"testing"
)

type errorFixture struct {
	Description string `json:"description"`
	Operation   string `json:"operation"`
	Request     struct {
		Method string `json:"method"`
		Path   string `json:"path"`
	} `json:"request"`
	Response struct {
		Status                   int             `json:"status"`
		ContentTypeWithoutAccept string          `json:"contentTypeWithoutAccept"`
		Text                     string          `json:"text"`
		JSON                     json.RawMessage `json:"json"`
	} `json:"response"`
}

type errorFixtureJSON struct {
	Kind     string              `json:"kind"`
	Fix      string              `json:"fix"`
	Text     string              `json:"text"`
	Problems []map[string]string `json:"problems"`
}

func (fixture errorFixture) operation() string {
	if fixture.Operation != "" {
		return fixture.Operation
	}
	return fixture.Request.Method + " " + strings.SplitN(fixture.Request.Path, "?", 2)[0]
}

func (fixture errorFixture) isVerify() bool {
	operation := fixture.operation()
	return operation == "PUT /mockserver/verify" || operation == "PUT /mockserver/verifySequence"
}

func (fixture errorFixture) sendsItsOwnCall() bool {
	return fixture.isVerify() || fixture.operation() == "PUT /mockserver/expectation"
}

// problemField is the value a typed problem holds for a fixture problem's key.
func problemField(t *testing.T, problem ServerErrorProblem, key string) string {
	t.Helper()
	switch key {
	case "kind":
		return problem.Kind
	case "schemaType":
		return problem.SchemaType
	case "keyword":
		return problem.Keyword
	case "location":
		return problem.Location
	case "pointer":
		return problem.Pointer
	case "message":
		return problem.Message
	case "hint":
		return problem.Hint
	case "expected":
		return problem.Expected
	case "found":
		return problem.Found
	}
	t.Errorf("the client keeps no problem field %s", key)
	return ""
}

func errorFixtures(t *testing.T) []errorFixture {
	t.Helper()
	files, err := filepath.Glob(filepath.Join("..", "test-fixtures", "errors", "*.json"))
	if err != nil || len(files) == 0 {
		t.Fatalf("no error fixtures found: %v", err)
	}
	sort.Strings(files)
	var fixtures []errorFixture
	for _, file := range files {
		data, err := os.ReadFile(file)
		if err != nil {
			t.Fatal(err)
		}
		var fixture errorFixture
		if err := json.Unmarshal(data, &fixture); err != nil {
			t.Fatalf("%s: %v", file, err)
		}
		fixtures = append(fixtures, fixture)
	}
	return fixtures
}

// answering serves every request with status, contentType and body, recording the Accept header sent.
func answering(t *testing.T, status int, contentType, body string, accept *string) *Client {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if accept != nil {
			*accept = r.Header.Get("Accept")
		}
		w.Header().Set("Content-Type", contentType)
		w.WriteHeader(status)
		_, _ = w.Write([]byte(body))
	}))
	t.Cleanup(server.Close)
	return NewFromURL(server.URL)
}

// callFor makes the client's own call for the operation when the test has one; otherwise Reset, a plain control-plane
// call whose answer goes through the same transport and error factory as every other.
func callFor(t *testing.T, client *Client, fixture errorFixture) error {
	t.Helper()
	var err error
	switch fixture.operation() {
	case "PUT /mockserver/expectation":
		_, err = client.When(Request().Path("/orders")).Respond(Response())
	case "PUT /mockserver/verify":
		err = client.Verify(Request().Method("GET").Path("/orders"), AtLeast(1))
	case "PUT /mockserver/verifySequence":
		err = client.VerifySequence(Request().Path("/login"), Request().Path("/orders"))
	default:
		err = client.Reset()
	}
	if err == nil {
		t.Fatalf("expected an error for %s", fixture.Description)
	}
	return err
}

func TestServerErrorFixtures_JSON(t *testing.T) {
	for _, fixture := range errorFixtures(t) {
		t.Run(fixture.Description, func(t *testing.T) {
			var want errorFixtureJSON
			if err := json.Unmarshal(fixture.Response.JSON, &want); err != nil {
				t.Fatal(err)
			}
			var accept string
			client := answering(t, fixture.Response.Status, "application/json; charset=utf-8", string(fixture.Response.JSON), &accept)

			err := callFor(t, client, fixture)

			if fixture.sendsItsOwnCall() && accept != "application/json" {
				t.Errorf("Accept = %q, want application/json", accept)
			}
			if err.Error() != want.Text {
				t.Fatalf("error = %q, want %q", err.Error(), want.Text)
			}
			if fixture.Response.Status == 406 && fixture.isVerify() {
				var verificationError *VerificationError
				if !errors.As(err, &verificationError) {
					t.Fatalf("want *VerificationError, got %T", err)
				}
				return
			}
			var serverError *ServerError
			if !errors.As(err, &serverError) {
				t.Fatalf("want *ServerError, got %T", err)
			}
			if serverError.Status != fixture.Response.Status || serverError.Kind != want.Kind || serverError.Fix != want.Fix {
				t.Errorf("got status %d kind %q fix %q, want %d %q %q", serverError.Status, serverError.Kind, serverError.Fix, fixture.Response.Status, want.Kind, want.Fix)
			}
			if serverError.Body != string(fixture.Response.JSON) {
				t.Errorf("body = %q", serverError.Body)
			}
			var gotJSON, wantJSON interface{}
			if json.Unmarshal([]byte(serverError.Body), &gotJSON) != nil || json.Unmarshal(fixture.Response.JSON, &wantJSON) != nil || !reflect.DeepEqual(gotJSON, wantJSON) {
				t.Errorf("the body does not parse to the fixture's JSON: %q", serverError.Body)
			}
			if len(serverError.Problems) != len(want.Problems) {
				t.Fatalf("problems = %+v, want %+v", serverError.Problems, want.Problems)
			}
			for i, problem := range want.Problems {
				for key, value := range problem {
					if got := problemField(t, serverError.Problems[i], key); got != value {
						t.Errorf("problem %d %s = %q, want %q", i, key, got, value)
					}
				}
			}
		})
	}
}

func TestServerErrorFixtures_TextFromAnOlderServer(t *testing.T) {
	for _, fixture := range errorFixtures(t) {
		t.Run(fixture.Description, func(t *testing.T) {
			client := answering(t, fixture.Response.Status, fixture.Response.ContentTypeWithoutAccept, fixture.Response.Text, nil)

			err := callFor(t, client, fixture)

			if err.Error() != fixture.Response.Text {
				t.Fatalf("error = %q, want %q", err.Error(), fixture.Response.Text)
			}
			if fixture.Response.Status == 406 && fixture.isVerify() {
				var verificationError *VerificationError
				if !errors.As(err, &verificationError) {
					t.Fatalf("want *VerificationError, got %T", err)
				}
				return
			}
			var serverError *ServerError
			if !errors.As(err, &serverError) {
				t.Fatalf("want *ServerError, got %T", err)
			}
			if serverError.Status != fixture.Response.Status || serverError.Kind != "" || serverError.Fix != "" || len(serverError.Problems) != 0 || serverError.Body != fixture.Response.Text {
				t.Errorf("got %+v", serverError)
			}
		})
	}
}

func TestServerError_NoBodyNamesTheStatus(t *testing.T) {
	err := answering(t, 404, "text/plain", "", nil).Verify(Request().Path("/orders"), nil)

	var serverError *ServerError
	if !errors.As(err, &serverError) || err.Error() != "HTTP 404" || serverError.Status != 404 || serverError.Body != "" {
		t.Fatalf("got %T %v", err, err)
	}
}

func TestServerError_VerifyPassesOnlyOn202(t *testing.T) {
	client := answering(t, 200, "text/plain", "", nil)
	for name, err := range map[string]error{
		"Verify":         client.Verify(Request().Path("/orders"), nil),
		"VerifySequence": client.VerifySequence(Request().Path("/orders")),
	} {
		var serverError *ServerError
		var verificationError *VerificationError
		if errors.As(err, &verificationError) {
			t.Errorf("%s: a 200 is not a failed verification: %v", name, err)
		}
		if !errors.As(err, &serverError) || serverError.Status != 200 || err.Error() != "HTTP 200" {
			t.Errorf("%s: want a *ServerError with status 200 and \"HTTP 200\", got %T %v", name, err, err)
		}
	}
}

func TestServerError_LongBodyIsCutAndMarked(t *testing.T) {
	x := strings.Repeat("x", MaxErrorBody)
	long := newServerError(500, []byte(x+strings.Repeat("x", 10)))
	if long.Error() != x+"\n[truncated by the client]" || long.Body != x+"\n[truncated by the client]" {
		t.Errorf("long body not cut and marked: message %d bytes, body %d bytes", len(long.Error()), len(long.Body))
	}
	exact := newServerError(500, []byte(x))
	if exact.Error() != x || exact.Body != x {
		t.Errorf("a body of exactly MaxErrorBody was changed")
	}
	split := newServerError(500, []byte(x[1:]+"é"))
	if split.Body != x[1:]+"\n[truncated by the client]" {
		t.Errorf("a cut character was kept in part: %q", split.Body[len(split.Body)-40:])
	}
}

func TestServerError_OlderServersJSONErrorField(t *testing.T) {
	_, err := answering(t, 403, "application/json", `{"error":"load generation not enabled"}`, nil).StartLoadScenarios("smoke")

	var featureDisabled *FeatureDisabledError
	var serverError *ServerError
	if !errors.As(err, &featureDisabled) || !errors.As(err, &serverError) {
		t.Fatalf("want *FeatureDisabledError wrapping *ServerError, got %T", err)
	}
	if err.Error() != "load generation not enabled" || serverError.Status != 403 {
		t.Errorf("got %q, status %d", err.Error(), serverError.Status)
	}
}

func TestServerError_ConnectionFailureIsNotAServerError(t *testing.T) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	address := listener.Addr().String()
	_ = listener.Close()

	err = NewFromURL("http://"+address).Verify(Request().Path("/orders"), nil)

	var serverError *ServerError
	var verificationError *VerificationError
	if err == nil || errors.As(err, &serverError) || errors.As(err, &verificationError) {
		t.Fatalf("want a transport error, got %T %v", err, err)
	}
	var netError net.Error
	if !errors.As(err, &netError) {
		t.Errorf("want a net.Error, got %T %v", err, err)
	}
}
