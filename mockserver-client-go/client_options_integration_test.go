package mockserver_test

import (
	"net/http"
	"os"
	"sync/atomic"
	"testing"
	"time"

	mockserver "github.com/mock-server/mockserver-monorepo/mockserver-client-go/v9"
)

type countingRoundTripper struct{ calls atomic.Int64 }

func (rt *countingRoundTripper) RoundTrip(req *http.Request) (*http.Response, error) {
	rt.calls.Add(1)
	return http.DefaultTransport.RoundTrip(req)
}

func TestIntegration_CallerHTTPClientIsUsedButNotChanged(t *testing.T) {
	skipIfNoServer(t)
	counter := &countingRoundTripper{}
	shared := &http.Client{Transport: counter}

	client := mockserver.NewFromURL(os.Getenv("MOCKSERVER_URL"),
		mockserver.WithHTTPClient(shared),
		mockserver.WithTimeout(5*time.Second),
	)
	if err := client.Reset(); err != nil {
		t.Fatalf("Reset through the caller's http.Client failed: %v", err)
	}
	if counter.calls.Load() == 0 {
		t.Error("Reset did not go through the caller's http.Client transport")
	}
	if shared.Timeout != 0 || shared.Transport != counter {
		t.Errorf("caller's http.Client changed: Timeout=%v Transport=%T", shared.Timeout, shared.Transport)
	}
}

func TestIntegration_BaseURLWithTrailingSlashReachesTheControlPlane(t *testing.T) {
	skipIfNoServer(t)

	client := mockserver.NewFromURL(os.Getenv("MOCKSERVER_URL") + "/")
	if _, err := client.Status(); err != nil {
		t.Fatalf("Status with a trailing-slash base URL failed: %v", err)
	}
}
