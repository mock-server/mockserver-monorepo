package mockserver_test

import (
	"net/url"
	"os"
	"strings"
	"testing"

	mockserver "github.com/mock-server/mockserver-monorepo/mockserver-client-go/v9"
)

// skipIfNoServer skips the test if MOCKSERVER_URL is not set or the server
// is unreachable.
//
// Set MOCKSERVER_REQUIRE_SERVER=true to turn every skip into a hard failure.
// CI does this: a skip that reports green is indistinguishable from a pass,
// so on CI a missing or unreachable server must fail the build loudly rather
// than quietly test nothing.
func skipIfNoServer(t *testing.T) *mockserver.Client {
	t.Helper()

	strict := os.Getenv("MOCKSERVER_REQUIRE_SERVER") == "true"
	bail := func(format string, args ...interface{}) {
		t.Helper()
		if strict {
			t.Fatalf("MOCKSERVER_REQUIRE_SERVER=true, refusing to skip: "+format, args...)
		}
		t.Skipf(format+"; skipping integration test", args...)
	}

	msURL := os.Getenv("MOCKSERVER_URL")
	if msURL == "" {
		bail("MOCKSERVER_URL not set")
		return nil
	}

	if _, err := url.Parse(msURL); err != nil {
		bail("MOCKSERVER_URL is not a valid URL: %v", err)
		return nil
	}

	client := mockserver.NewFromURL(msURL)
	if !client.IsRunning() {
		bail("MockServer at %s is not reachable", msURL)
		return nil
	}
	return client
}

func TestIntegration_CreateAndVerify(t *testing.T) {
	client := skipIfNoServer(t)

	// Reset to start clean
	if err := client.Reset(); err != nil {
		t.Fatalf("Reset failed: %v", err)
	}

	// Create an expectation
	_, err := client.When(
		mockserver.Request().Method("GET").Path("/integration-test"),
	).Respond(
		mockserver.Response().StatusCode(200).Body("integration OK"),
	)
	if err != nil {
		t.Fatalf("When/Respond failed: %v", err)
	}

	// Retrieve active expectations
	expectations, err := client.RetrieveActiveExpectations(nil)
	if err != nil {
		t.Fatalf("RetrieveActiveExpectations failed: %v", err)
	}
	if len(expectations) == 0 {
		t.Error("expected at least 1 active expectation")
	}

	// Clear
	if err := client.Clear(mockserver.Request().Path("/integration-test"), mockserver.ClearAll); err != nil {
		t.Fatalf("Clear failed: %v", err)
	}

	// Reset again
	if err := client.Reset(); err != nil {
		t.Fatalf("final Reset failed: %v", err)
	}
}

func TestIntegration_Verify(t *testing.T) {
	client := skipIfNoServer(t)
	mustReset(t, client)

	if _, err := client.When(mockserver.Request().Path("/verify-x")).
		Respond(mockserver.Response().StatusCode(200)); err != nil {
		t.Fatalf("creating expectation: %v", err)
	}
	send(t, newReq(t, "/verify-x"))

	if err := client.Verify(mockserver.Request().Path("/verify-x"), nil); err != nil {
		t.Errorf("Verify(/verify-x, nil) after one request: %v", err)
	}
	if err := client.Verify(mockserver.Request().Path("/verify-x"), mockserver.AtLeast(1)); err != nil {
		t.Errorf("Verify(/verify-x, AtLeast(1)) after one request: %v", err)
	}
	if err := client.Verify(mockserver.Request().Path("/verify-x"), mockserver.ExactlyTimes(1)); err != nil {
		t.Errorf("Verify(/verify-x, ExactlyTimes(1)) after one request: %v", err)
	}
	assertVerificationError(t, "Verify(/verify-y, AtLeast(1))",
		client.Verify(mockserver.Request().Path("/verify-y"), mockserver.AtLeast(1)), "Request not found")
	// "never" must fail after one request, not pass as "exactly once"
	assertVerificationError(t, "Verify(/verify-x, Never())",
		client.Verify(mockserver.Request().Path("/verify-x"), mockserver.Never()), "")
	assertVerificationError(t, "Verify(/verify-x, ExactlyTimes(0))",
		client.Verify(mockserver.Request().Path("/verify-x"), mockserver.ExactlyTimes(0)), "")
	// a literal meaning "at least 3" must fail after one request
	assertVerificationError(t, "Verify(/verify-x, &VerificationTimes{AtLeast: 3})",
		client.Verify(mockserver.Request().Path("/verify-x"), &mockserver.VerificationTimes{AtLeast: 3}), "")
	// nil means at least once, so a second request must not turn it into a failure
	send(t, newReq(t, "/verify-x"))
	if err := client.Verify(mockserver.Request().Path("/verify-x"), nil); err != nil {
		t.Errorf("Verify(/verify-x, nil) after two requests: %v", err)
	}
	assertVerificationError(t, "Verify(/verify-y, nil)",
		client.Verify(mockserver.Request().Path("/verify-y"), nil), "Request not found at least once")
	if err := client.Verify(mockserver.Request().Path("/verify-y"), mockserver.Never()); err != nil {
		t.Errorf("Verify(/verify-y, Never()) with no /verify-y traffic: %v", err)
	}
	// the zero literal is rejected rather than guessed at
	if err := client.Verify(mockserver.Request().Path("/verify-y"), &mockserver.VerificationTimes{}); err == nil ||
		!strings.Contains(err.Error(), "ambiguous") {
		t.Errorf("Verify(/verify-y, &VerificationTimes{}): want the ambiguity error, got %v", err)
	}

	mustReset(t, client)
}

func TestIntegration_VerifySequence(t *testing.T) {
	client := skipIfNoServer(t)
	mustReset(t, client)

	for _, path := range []string{"/seq-a", "/seq-b"} {
		if _, err := client.When(mockserver.Request().Method("GET").Path(path)).
			Respond(mockserver.Response().StatusCode(200)); err != nil {
			t.Fatal(err)
		}
	}
	send(t, newReq(t, "/seq-a"))
	send(t, newReq(t, "/seq-b"))

	if err := client.VerifySequence(
		mockserver.Request().Path("/seq-a"),
		mockserver.Request().Path("/seq-b"),
	); err != nil {
		t.Errorf("VerifySequence in the order sent: %v", err)
	}
	assertVerificationError(t, "VerifySequence out of order", client.VerifySequence(
		mockserver.Request().Path("/seq-b"),
		mockserver.Request().Path("/seq-a"),
	), "Request sequence not found")

	mustReset(t, client)
}

// A keyMatchStyle matcher must survive a retrieve: before, one such expectation
// made RetrieveActiveExpectations fail to decode for every expectation.
func TestIntegration_KeyMatchStyleSurvivesRetrieve(t *testing.T) {
	client := skipIfNoServer(t)
	mustReset(t, client)

	if _, err := client.When(mockserver.Request().Path("/kms").
		Header("X-A", "b").HeaderKeyMatchStyle(mockserver.KeyMatchStyleMatchingKey).
		QueryStringParameter("q", "1").QueryStringParameterKeyMatchStyle(mockserver.KeyMatchStyleMatchingKey),
	).Respond(mockserver.Response().StatusCode(200)); err != nil {
		t.Fatalf("creating expectation: %v", err)
	}
	if _, err := client.When(mockserver.Request().Path("/plain")).
		Respond(mockserver.Response().StatusCode(200)); err != nil {
		t.Fatalf("creating expectation: %v", err)
	}

	expectations, err := client.RetrieveActiveExpectations(nil)
	if err != nil {
		t.Fatalf("RetrieveActiveExpectations: %v", err)
	}
	if len(expectations) != 2 {
		t.Fatalf("expected 2 expectations, got %d", len(expectations))
	}
	var found bool
	for _, e := range expectations {
		if e.HttpRequest.Path != "/kms" {
			continue
		}
		found = true
		if e.HttpRequest.HeaderKeyMatchStyle != mockserver.KeyMatchStyleMatchingKey ||
			e.HttpRequest.QueryStringParameterKeyMatchStyle != mockserver.KeyMatchStyleMatchingKey {
			t.Errorf("keyMatchStyle lost on retrieve: %+v", e.HttpRequest)
		}
		if _, ok := e.HttpRequest.Headers["keyMatchStyle"]; ok {
			t.Errorf("keyMatchStyle read as a header name: %v", e.HttpRequest.Headers)
		}
		// re-sending the retrieved expectation must be accepted
		if _, err := client.Upsert(e); err != nil {
			t.Errorf("re-sending the retrieved expectation: %v", err)
		}
	}
	if !found {
		t.Error("the /kms expectation was not retrieved")
	}

	mustReset(t, client)
}

func assertVerificationError(t *testing.T, what string, err error, wantText string) {
	t.Helper()
	verr, ok := err.(*mockserver.VerificationError)
	if !ok {
		t.Errorf("%s: want *VerificationError, got %T: %v", what, err, err)
		return
	}
	if wantText != "" && !strings.Contains(verr.Message, wantText) {
		t.Errorf("%s: message %q does not contain %q", what, verr.Message, wantText)
	}
}
