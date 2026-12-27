package mockserver

import (
	"crypto/tls"
	"crypto/x509"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"sync"
	"testing"
	"time"
)

func TestWithContextPath_NormalisesPath(t *testing.T) {
	cases := []struct {
		contextPath string
		wantPath    string
	}{
		{"api", "/api/mockserver/reset"},
		{"/api", "/api/mockserver/reset"},
		{"/api/", "/api/mockserver/reset"},
		{"api/", "/api/mockserver/reset"},
		{"/a/b/", "/a/b/mockserver/reset"},
		{"", "/mockserver/reset"},
		{"/", "/mockserver/reset"},
	}
	for _, tc := range cases {
		t.Run(tc.contextPath, func(t *testing.T) {
			var gotPath string
			ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				gotPath = r.URL.Path
				w.WriteHeader(http.StatusOK)
			}))
			defer ts.Close()

			if err := NewFromURL(ts.URL, WithContextPath(tc.contextPath)).Reset(); err != nil {
				t.Fatalf("reset failed: %v", err)
			}
			if gotPath != tc.wantPath {
				t.Errorf("WithContextPath(%q) sent path %q, want %q", tc.contextPath, gotPath, tc.wantPath)
			}
		})
	}
}

func TestNewFromURL_TrailingSlashDoesNotDoubleTheSeparator(t *testing.T) {
	var gotPath string
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		gotPath = r.URL.Path
		w.WriteHeader(http.StatusOK)
	}))
	defer ts.Close()

	if err := NewFromURL(ts.URL + "/").Reset(); err != nil {
		t.Fatalf("reset failed: %v", err)
	}
	if gotPath != "/mockserver/reset" {
		t.Errorf("sent path %q, want /mockserver/reset", gotPath)
	}
}

func TestWithHTTPClient_OptionsLeaveCallerClientUnchanged(t *testing.T) {
	caPEM, _, _ := generateCert(t, "MockServer Test CA", true)
	userClient := &http.Client{}

	client := NewFromURL("https://localhost:1080",
		WithHTTPClient(userClient),
		WithTimeout(7*time.Second),
		WithCACertPEM(caPEM),
	)

	if userClient.Timeout != 0 {
		t.Errorf("caller's http.Client Timeout changed to %v", userClient.Timeout)
	}
	if userClient.Transport != nil {
		t.Errorf("caller's http.Client Transport changed to %T", userClient.Transport)
	}
	if client.httpClient.Timeout != 7*time.Second {
		t.Errorf("client timeout = %v, want 7s", client.httpClient.Timeout)
	}
	cfg := client.httpClient.Transport.(*http.Transport).TLSClientConfig
	if cfg == nil || cfg.RootCAs == nil {
		t.Fatal("expected the CA option to reach the client's own transport")
	}
}

func TestWithHTTPClient_OptionsLeaveCallerTransportUnchanged(t *testing.T) {
	caPEM, _, _ := generateCert(t, "MockServer Test CA", true)
	userTransport := &http.Transport{MaxIdleConns: 3}
	userClient := &http.Client{Transport: userTransport}

	client := NewFromURL("https://localhost:1080", WithHTTPClient(userClient), WithCACertPEM(caPEM))

	// Transport.Clone gives the original the TLSClientConfig its own HTTP/2
	// setup would on first use; the CA must not land on it.
	if cfg := userTransport.TLSClientConfig; cfg != nil && (cfg.RootCAs != nil || cfg == client.tlsConfig) {
		t.Error("caller's http.Transport received the CA option")
	}
	if userClient.Transport != userTransport {
		t.Error("caller's http.Client Transport was replaced")
	}
	transport := client.httpClient.Transport.(*http.Transport)
	if transport == userTransport {
		t.Fatal("client must configure a copy of the caller's transport, not the transport itself")
	}
	if transport.MaxIdleConns != 3 {
		t.Errorf("copied transport lost the caller's settings: MaxIdleConns = %d", transport.MaxIdleConns)
	}
	if transport.TLSClientConfig == nil || transport.TLSClientConfig.RootCAs == nil {
		t.Fatal("expected the CA option on the client's copy of the transport")
	}
}

func TestWithHTTPClient_DefaultClientIsNotMutated(t *testing.T) {
	before := *http.DefaultClient

	NewFromURL("https://localhost:1080", WithHTTPClient(http.DefaultClient), WithTimeout(9*time.Second))

	if http.DefaultClient.Timeout != before.Timeout || http.DefaultClient.Transport != before.Transport {
		t.Errorf("http.DefaultClient changed: Timeout %v -> %v", before.Timeout, http.DefaultClient.Timeout)
	}
}

// A used http.DefaultTransport carries a TLSClientConfig (HTTP/2 setup adds
// one), so the transport the client clones from it must still receive the CA.
func TestWithHTTPClient_CATrustedWhenTransportClonedFromUsedDefault(t *testing.T) {
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	defer plain.Close()
	resp, err := http.DefaultTransport.RoundTrip(mustNewRequest(t, plain.URL))
	if err != nil {
		t.Fatalf("warm-up request failed: %v", err)
	}
	resp.Body.Close()

	ts := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ports":[1080]}`))
	}))
	defer ts.Close()
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: ts.Certificate().Raw})

	client := NewFromURL(ts.URL, WithHTTPClient(&http.Client{}), WithCACertPEM(caPEM))
	if _, err := client.Status(); err != nil {
		t.Fatalf("TLS request with the CA option failed: %v", err)
	}
}

func newCATLSServer(t *testing.T) (*httptest.Server, []byte) {
	t.Helper()
	ts := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"ports":[1080]}`))
	}))
	t.Cleanup(ts.Close)
	return ts, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: ts.Certificate().Raw})
}

// The first client's Transport.Clone runs HTTP/2 setup on the shared transport,
// which gives it an h2-only TLSClientConfig; that must not hide the CA option
// from the second client.
func TestWithHTTPClient_TwoClientsSharingOneCallerTransportBothTrustTheCA(t *testing.T) {
	ts, caPEM := newCATLSServer(t)
	shared := &http.Client{Transport: &http.Transport{}}

	for i := 1; i <= 2; i++ {
		client := NewFromURL(ts.URL, WithHTTPClient(shared), WithCACertPEM(caPEM))
		if _, err := client.Status(); err != nil {
			t.Fatalf("client %d: TLS request with the CA option failed: %v", i, err)
		}
	}
}

func TestWithHTTPClient_CallerTransportClonedFromDefaultTrustsTheCA(t *testing.T) {
	ts, caPEM := newCATLSServer(t)
	caller := &http.Client{Transport: http.DefaultTransport.(*http.Transport).Clone()}

	client := NewFromURL(ts.URL, WithHTTPClient(caller), WithCACertPEM(caPEM))
	if _, err := client.Status(); err != nil {
		t.Fatalf("TLS request with the CA option failed: %v", err)
	}
}

func TestCallerConfiguredTLS(t *testing.T) {
	pool := x509.NewCertPool()
	cases := []struct {
		name string
		cfg  *tls.Config
		want bool
	}{
		{"nil", nil, false},
		{"empty", &tls.Config{}, false},
		{"HTTP/2 setup only", &tls.Config{NextProtos: []string{"h2", "http/1.1"}}, false},
		{"other protocol", &tls.Config{NextProtos: []string{"acme-tls/1"}}, true},
		{"server name", &tls.Config{ServerName: "example"}, true},
		{"root CAs with HTTP/2 protocols", &tls.Config{RootCAs: pool, NextProtos: []string{"h2"}}, true},
		{"minimum version", &tls.Config{MinVersion: tls.VersionTLS13}, true},
		{"skip verify", &tls.Config{InsecureSkipVerify: true}, true},
	}
	for _, tc := range cases {
		if got := callerConfiguredTLS(tc.cfg); got != tc.want {
			t.Errorf("%s: callerConfiguredTLS = %v, want %v", tc.name, got, tc.want)
		}
	}
}

func TestWithHTTPClient_SharedCallerClientIsSafeForConcurrentClients(t *testing.T) {
	caPEM, _, _ := generateCert(t, "MockServer Test CA", true)
	shared := &http.Client{}
	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func(i int) {
			defer wg.Done()
			NewFromURL("https://localhost:1080",
				WithHTTPClient(shared),
				WithTimeout(time.Duration(i+1)*time.Second),
				WithCACertPEM(caPEM),
			)
		}(i)
	}
	wg.Wait()
	if shared.Timeout != 0 || shared.Transport != nil {
		t.Errorf("shared caller client changed: Timeout=%v Transport=%T", shared.Timeout, shared.Transport)
	}
}

// Run with -race: New clones the shared transport while other clients do too.
func TestWithHTTPClient_ConcurrentClientsSharingOneCallerTransport(t *testing.T) {
	ts, caPEM := newCATLSServer(t)
	shared := &http.Client{Transport: &http.Transport{}}
	var wg sync.WaitGroup
	errs := make(chan error, 16)
	for i := 0; i < 16; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			client := NewFromURL(ts.URL, WithHTTPClient(shared), WithCACertPEM(caPEM))
			if _, err := client.Status(); err != nil {
				errs <- err
			}
			_ = client.webSocketTLSConfig()
		}()
	}
	wg.Wait()
	close(errs)
	for err := range errs {
		t.Errorf("concurrent client: %v", err)
	}
}

// Run with -race: New clones the transport while the caller is sending on it.
func TestWithHTTPClient_NewWhileCallerUsesItsTransport(t *testing.T) {
	ts, caPEM := newCATLSServer(t)
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	defer plain.Close()
	caller := &http.Client{Transport: &http.Transport{}}

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		if resp, err := caller.Get(plain.URL); err == nil {
			resp.Body.Close()
		}
	}()
	go func() {
		defer wg.Done()
		client := NewFromURL(ts.URL, WithHTTPClient(caller), WithCACertPEM(caPEM))
		if _, err := client.Status(); err != nil {
			t.Errorf("client: %v", err)
		}
	}()
	wg.Wait()
}

// Run with -race: with no TLS options the WebSocket config comes from the caller's
// transport, which net/http's HTTP/2 setup writes on the caller's first request.
func TestWithHTTPClient_WebSocketTLSConfigWhileCallerSendsFirstRequest(t *testing.T) {
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	defer plain.Close()
	for i := 0; i < 8; i++ {
		caller := &http.Client{Transport: &http.Transport{}}
		client := NewFromURL("https://localhost:1080", WithHTTPClient(caller))

		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			if resp, err := caller.Get(plain.URL); err == nil {
				resp.Body.Close()
			}
		}()
		go func() {
			defer wg.Done()
			if ws := client.webSocketTLSConfig(); ws != nil && len(ws.NextProtos) != 0 {
				t.Errorf("websocket TLS config has ALPN %v", ws.NextProtos)
			}
		}()
		wg.Wait()
		caller.CloseIdleConnections()
	}
}

// Pins that the caller's own TLS config wins over the CA option, and that the
// WebSocket gets it without ALPN while the caller sends its first request.
func TestWithHTTPClient_WebSocketUsesCallerTLSWhileCallerSendsFirstRequest(t *testing.T) {
	caPEM, _, _ := generateCert(t, "MockServer Test CA", true)
	plain := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
	defer plain.Close()
	for i := 0; i < 8; i++ {
		caller := &http.Client{Transport: &http.Transport{
			ForceAttemptHTTP2: true,
			TLSClientConfig:   &tls.Config{ServerName: "caller.example"},
		}}
		client := NewFromURL("https://localhost:1080", WithHTTPClient(caller), WithCACertPEM(caPEM))

		var wg sync.WaitGroup
		wg.Add(2)
		go func() {
			defer wg.Done()
			if resp, err := caller.Get(plain.URL); err == nil {
				resp.Body.Close()
			}
		}()
		go func() {
			defer wg.Done()
			ws := client.webSocketTLSConfig()
			if ws == nil || ws.ServerName != "caller.example" || ws.RootCAs != nil || len(ws.NextProtos) != 0 {
				t.Errorf("websocket TLS config = %+v, want the caller's config without ALPN", ws)
			}
		}()
		wg.Wait()
		caller.CloseIdleConnections()
	}
}

func TestWebSocketTLSConfig_IsTheClientsOwnConfigNotTheTransportsCopy(t *testing.T) {
	ts, caPEM := newCATLSServer(t)
	client := NewFromURL(ts.URL, WithCACertPEM(caPEM))
	if _, err := client.Status(); err != nil {
		t.Fatalf("status: %v", err)
	}
	if transportCfg := client.httpClient.Transport.(*http.Transport).TLSClientConfig; transportCfg == client.tlsConfig {
		t.Error("the transport must hold a copy of the client's TLS config")
	}
	ws := client.webSocketTLSConfig()
	if ws == nil || ws.RootCAs == nil || len(ws.NextProtos) != 0 {
		t.Errorf("websocket TLS config = %+v, want the CA and no ALPN", ws)
	}
}

func mustNewRequest(t *testing.T, url string) *http.Request {
	t.Helper()
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		t.Fatal(err)
	}
	return req
}
