package mockserver_test

import (
	"crypto/tls"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	mockserver "github.com/mock-server/mockserver-monorepo/mockserver-client-go/v9"
)

// Live TLS tests for the HTTP control plane. MOCKSERVER_TLS_URL names a MockServer whose CA is
// test-fixtures/tls/ca.pem; MOCKSERVER_MTLS_URL names one that also requires a client certificate
// signed by that CA. See test-fixtures/tls/README.md for how to start both.

var tlsFixtures = filepath.Join("..", "test-fixtures", "tls")

func tlsServerURL(t *testing.T, envName string) string {
	t.Helper()
	u := os.Getenv(envName)
	if u == "" {
		if os.Getenv("MOCKSERVER_REQUIRE_SERVER") == "true" {
			t.Fatalf("MOCKSERVER_REQUIRE_SERVER=true, refusing to skip: %s not set", envName)
		}
		t.Skipf("%s not set; skipping TLS integration test", envName)
	}
	return u
}

func tlsRoundTrip(t *testing.T, client *mockserver.Client) {
	t.Helper()
	path := "/tls-live-" + strings.ReplaceAll(t.Name(), "/", "-")
	if _, err := client.When(mockserver.Request().Path(path)).
		Respond(mockserver.Response().StatusCode(200)); err != nil {
		t.Fatalf("create expectation over TLS: %v", err)
	}
	active, err := client.RetrieveActiveExpectations(mockserver.Request().Path(path))
	if err != nil {
		t.Fatalf("retrieve expectations over TLS: %v", err)
	}
	if len(active) != 1 {
		t.Fatalf("want 1 active expectation for %s, got %d", path, len(active))
	}
	if err := client.Clear(mockserver.Request().Path(path), mockserver.ClearAll); err != nil {
		t.Fatalf("clear over TLS: %v", err)
	}
}

func expectTLSFailure(t *testing.T, client *mockserver.Client, want string) {
	t.Helper()
	err := client.Reset()
	if err == nil {
		t.Fatalf("want a TLS failure, got success")
	}
	if !strings.Contains(err.Error(), want) {
		t.Fatalf("want error containing %q, got %v", want, err)
	}
}

func TestIntegrationTLSTrustedCA(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_TLS_URL")
	client := mockserver.NewFromURL(u, mockserver.WithCACertPEMPath(filepath.Join(tlsFixtures, "ca.pem")))
	tlsRoundTrip(t, client)
}

func TestIntegrationTLSRejectsServerNotSignedByConfiguredCA(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_TLS_URL")
	client := mockserver.NewFromURL(u, mockserver.WithCACertPEMPath(filepath.Join(tlsFixtures, "other-ca.pem")))
	expectTLSFailure(t, client, "certificate signed by unknown authority")
}

func TestIntegrationTLSRejectsUntrustedServerByDefault(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_TLS_URL")
	expectTLSFailure(t, mockserver.NewFromURL(u), "certificate")
}

func TestIntegrationTLSInsecureSkipVerify(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_TLS_URL")
	insecure := &http.Client{
		Timeout: 30 * time.Second,
		Transport: &http.Transport{
			TLSClientConfig: &tls.Config{InsecureSkipVerify: true}, //nolint:gosec // the case under test
		},
	}
	tlsRoundTrip(t, mockserver.NewFromURL(u, mockserver.WithHTTPClient(insecure)))
}

func TestIntegrationTLSMutualWithClientCertificate(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_MTLS_URL")
	client := mockserver.NewFromURL(u,
		mockserver.WithCACertPEMPath(filepath.Join(tlsFixtures, "ca.pem")),
		mockserver.WithClientCertPEM(filepath.Join(tlsFixtures, "leaf-cert.pem"), filepath.Join(tlsFixtures, "leaf-key.pem")),
	)
	tlsRoundTrip(t, client)
}

func TestIntegrationTLSMutualFailsWithoutClientCertificate(t *testing.T) {
	u := tlsServerURL(t, "MOCKSERVER_MTLS_URL")
	client := mockserver.NewFromURL(u, mockserver.WithCACertPEMPath(filepath.Join(tlsFixtures, "ca.pem")))
	expectTLSFailure(t, client, "certificate required")
}
