package mockserver

import (
	"bytes"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"reflect"
	"strings"
	"sync"
	"time"
)

// Client is a MockServer control-plane client.
type Client struct {
	baseURL      string
	httpClient   *http.Client
	bpMu         sync.Mutex // guards breakpointWS lazy-init and close
	breakpointWS *breakpointWSClient

	// bearerTokenSupplier, when non-nil, is invoked for every control-plane
	// request to obtain the token attached as "Authorization: Bearer <token>".
	bearerTokenSupplier func() string

	// basicAuthorization, when non-empty, is the "Basic <credentials>" value
	// attached when no bearer token is supplied.
	basicAuthorization string

	// tlsConfig accumulates CA roots and client certificates from the
	// WithCACert*/WithClientCert* options. It is applied to the http.Client's
	// Transport (creating one if the user did not supply their own).
	tlsConfig *tls.Config
	// tlsConfigErr captures the first error encountered while building
	// tlsConfig so it can surface on the next request rather than panicking
	// inside an option.
	tlsConfigErr error
	// userSuppliedHTTPClient records that the caller provided an http.Client
	// via WithHTTPClient, in which case a user-supplied Transport.TLSClientConfig
	// takes precedence over the CA/client-cert options.
	userSuppliedHTTPClient bool
	// webSocketTLS is the TLS configuration the callback WebSocket starts from,
	// taken once in New so the caller's live Transport is never read later.
	webSocketTLS *tls.Config
}

// Option configures a Client.
type Option func(*Client)

// WithHTTPClient sets a custom http.Client for the MockServer client.
//
// The client works on a copy of c, taken when the option is applied, so
// WithTimeout and the TLS options never change c itself, its Transport, or a
// shared client such as http.DefaultClient. Changes made to c's Timeout, Jar
// or CheckRedirect after New no longer reach the MockServer client; its
// Transport is still shared. A nil c keeps the default client.
//
// Precedence: if the supplied http.Client has a *http.Transport whose
// TLSClientConfig sets anything beyond the "h2"/"http/1.1" NextProtos that
// net/http's own HTTP/2 setup adds, that configuration is used as it is and
// the WithCACert*/WithClientCert* options are NOT applied on top of it (the
// caller is in full control of TLS). Otherwise the CA/client-cert options are
// applied to a clone of its Transport (or of http.DefaultTransport when it has
// none), replacing that HTTP/2-only TLSClientConfig on the clone.
func WithHTTPClient(c *http.Client) Option {
	return func(client *Client) {
		if c == nil {
			return
		}
		copied := *c
		client.httpClient = &copied
		client.userSuppliedHTTPClient = true
	}
}

// WithControlPlaneBearerToken attaches "Authorization: Bearer <token>" to every
// control-plane request the client sends. Use this when MockServer is started
// with mockserver.controlPlaneJWTAuthenticationRequired (the client does not
// generate the JWT — supply the token string yourself).
func WithControlPlaneBearerToken(token string) Option {
	return func(client *Client) {
		client.bearerTokenSupplier = func() string { return token }
	}
}

// WithControlPlaneBearerTokenSupplier attaches "Authorization: Bearer <token>"
// to every control-plane request, calling the supplied function once per
// request so a short-lived/refreshable token can be provided. If supplier
// returns an empty string, no Authorization header is attached for that request.
func WithControlPlaneBearerTokenSupplier(supplier func() string) Option {
	return func(client *Client) {
		client.bearerTokenSupplier = supplier
	}
}

// WithControlPlaneBasicAuthentication attaches "Authorization: Basic ..." with
// the given username and password to every control-plane request and to the
// callback/breakpoint WebSocket upgrade. Use this when MockServer is started
// with mockserver.controlPlaneBasicAuthenticationRequired; MockServer refuses
// Basic credentials without TLS, so compose with WithTLS. A bearer token, when
// also configured and non-empty, is sent instead. An empty username, or one
// containing ':', cannot be sent in Basic credentials: every request then
// fails with that error.
func WithControlPlaneBasicAuthentication(username, password string) Option {
	return func(client *Client) {
		if username == "" || strings.Contains(username, ":") {
			client.basicAuthorization = ""
			client.setTLSConfigErr(fmt.Errorf("mockserver: WithControlPlaneBasicAuthentication needs a non-empty username without ':'"))
			return
		}
		client.basicAuthorization = "Basic " + base64.StdEncoding.EncodeToString([]byte(username+":"+password))
	}
}

// authorization is the control-plane Authorization header value: the bearer
// token when one is supplied, else the Basic credentials, else "".
func (c *Client) authorization() string {
	if c.bearerTokenSupplier != nil {
		if token := c.bearerTokenSupplier(); token != "" {
			return "Bearer " + token
		}
	}
	return c.basicAuthorization
}

// WithCACertPEMPath trusts the CA certificate(s) in the given PEM file when
// connecting to an HTTPS MockServer, so a server presenting a certificate
// signed by that CA validates. Compose with WithTLS to use HTTPS.
func WithCACertPEMPath(path string) Option {
	return func(client *Client) {
		pem, err := os.ReadFile(path)
		if err != nil {
			client.setTLSConfigErr(fmt.Errorf("mockserver: read CA cert %q: %w", path, err))
			return
		}
		WithCACertPEM(pem)(client)
	}
}

// WithCACertPEM trusts the CA certificate(s) in the given PEM bytes when
// connecting to an HTTPS MockServer. Compose with WithTLS to use HTTPS.
func WithCACertPEM(pem []byte) Option {
	return func(client *Client) {
		cfg := client.ensureTLSConfig()
		if cfg.RootCAs == nil {
			cfg.RootCAs = x509.NewCertPool()
		}
		if !cfg.RootCAs.AppendCertsFromPEM(pem) {
			client.setTLSConfigErr(fmt.Errorf("mockserver: no valid CA certificates found in PEM"))
		}
	}
}

// WithClientCertPEM presents the given client certificate + private key (PEM
// files) for mutual TLS when connecting to MockServer started with
// mockserver.controlPlaneTLSMutualAuthenticationRequired.
func WithClientCertPEM(certPath, keyPath string) Option {
	return func(client *Client) {
		cert, err := tls.LoadX509KeyPair(certPath, keyPath)
		if err != nil {
			client.setTLSConfigErr(fmt.Errorf("mockserver: load client cert/key: %w", err))
			return
		}
		cfg := client.ensureTLSConfig()
		cfg.Certificates = append(cfg.Certificates, cert)
		cfg.GetClientCertificate = presentConfiguredClientCertificate(cfg.Certificates)
	}
}

// presentConfiguredClientCertificate always presents a configured client certificate. With only
// tls.Config.Certificates, crypto/tls sends no certificate when the server's acceptable-CA names
// differ byte for byte from the certificate's issuer, for example PrintableString against
// UTF8String for the same name, which RFC 5280 treats as equal; the handshake then fails with
// "certificate required". It prefers the first certificate the server says it accepts.
func presentConfiguredClientCertificate(certs []tls.Certificate) func(*tls.CertificateRequestInfo) (*tls.Certificate, error) {
	return func(info *tls.CertificateRequestInfo) (*tls.Certificate, error) {
		for i := range certs {
			if info.SupportsCertificate(&certs[i]) == nil {
				return &certs[i], nil
			}
		}
		return &certs[0], nil
	}
}

// WithTimeout sets the HTTP timeout for the MockServer client.
func WithTimeout(d time.Duration) Option {
	return func(client *Client) {
		client.httpClient.Timeout = d
	}
}

// WithContextPath sets a context path prefix (e.g., "/mockserver-proxy").
// "api", "/api" and "/api/" are all sent as "/api/mockserver/...".
func WithContextPath(path string) Option {
	return func(client *Client) {
		if trimmed := strings.Trim(path, "/"); trimmed != "" {
			client.baseURL = client.baseURL + "/" + trimmed
		}
	}
}

// WithTLS configures the client to use HTTPS.
func WithTLS() Option {
	return func(client *Client) {
		u, _ := url.Parse(client.baseURL)
		u.Scheme = "https"
		client.baseURL = u.String()
	}
}

// New creates a new MockServer client.
//
// Example:
//
//	client := mockserver.New("localhost", 1080)
func New(host string, port int, opts ...Option) *Client {
	c := &Client{
		baseURL: fmt.Sprintf("http://%s:%d", host, port),
		httpClient: &http.Client{
			Timeout: 30 * time.Second,
		},
	}
	for _, opt := range opts {
		opt(c)
	}
	c.applyTLSConfig()
	c.warnIfBasicWithoutTLS()
	return c
}

// NewFromURL creates a new MockServer client from a full base URL.
//
// Example:
//
//	client := mockserver.NewFromURL("http://mockserver.internal:1080")
func NewFromURL(baseURL string, opts ...Option) *Client {
	c := &Client{
		baseURL: strings.TrimRight(baseURL, "/"),
		httpClient: &http.Client{
			Timeout: 30 * time.Second,
		},
	}
	for _, opt := range opts {
		opt(c)
	}
	c.applyTLSConfig()
	c.warnIfBasicWithoutTLS()
	return c
}

// warnIfBasicWithoutTLS warns, once per client, that Basic credentials would
// cross the network readable and that MockServer refuses them without TLS.
func (c *Client) warnIfBasicWithoutTLS() {
	if c.basicAuthorization != "" && strings.HasPrefix(strings.ToLower(c.baseURL), "http://") {
		log.Printf("mockserver: control-plane Basic credentials are configured without TLS, so the password can be read on the network, and MockServer refuses them unless controlPlaneBasicAuthenticationAllowInsecure is set (tests only); use WithTLS")
	}
}

// ensureTLSConfig lazily creates the accumulating tls.Config used by the
// CA/client-cert options.
func (c *Client) ensureTLSConfig() *tls.Config {
	if c.tlsConfig == nil {
		c.tlsConfig = &tls.Config{MinVersion: tls.VersionTLS12}
	}
	return c.tlsConfig
}

// setTLSConfigErr records the first TLS configuration error so it surfaces on
// the next request rather than panicking inside an option.
func (c *Client) setTLSConfigErr(err error) {
	if c.tlsConfigErr == nil {
		c.tlsConfigErr = err
	}
}

// applyTLSConfig installs the accumulated tls.Config onto a clone of the
// http.Client's Transport, so a caller's Transport is never modified. If the
// user supplied their own http.Client whose Transport carries a TLSClientConfig
// of their own (see callerConfiguredTLS), that configuration takes precedence.
// It also records the configuration the callback WebSocket uses.
func (c *Client) applyTLSConfig() {
	c.webSocketTLS = c.tlsConfig

	var transport *http.Transport
	switch existing := c.httpClient.Transport.(type) {
	case nil:
	case *http.Transport:
		if existing != nil {
			// Clone first: it runs the shared transport's HTTP/2 setup under its
			// own lock, so the caller's TLS config is only read from the clone.
			transport = existing.Clone()
			if transport.TLSClientConfig != nil && (c.tlsConfig == nil ||
				(c.userSuppliedHTTPClient && callerConfiguredTLS(transport.TLSClientConfig))) {
				c.webSocketTLS = transport.TLSClientConfig
				return
			}
		}
	default:
		// A custom RoundTripper is fully in the caller's control.
		return
	}
	if c.tlsConfig == nil {
		return
	}
	if transport == nil {
		transport = http.DefaultTransport.(*http.Transport).Clone()
	}
	// A copy, because net/http's HTTP/2 setup rewrites the NextProtos of the
	// config it is given, and c.tlsConfig is also read for the WebSocket.
	transport.TLSClientConfig = c.tlsConfig.Clone()
	c.httpClient.Transport = transport
}

// callerConfiguredTLS reports whether cfg holds TLS settings of the caller's,
// rather than only what net/http's lazy HTTP/2 setup adds to a used (or cloned)
// Transport: an otherwise empty tls.Config whose NextProtos are "h2"/"http/1.1".
func callerConfiguredTLS(cfg *tls.Config) bool {
	if cfg == nil {
		return false
	}
	for _, proto := range cfg.NextProtos {
		if proto != "h2" && proto != "http/1.1" {
			return true
		}
	}
	withoutProtos := cfg.Clone()
	withoutProtos.NextProtos = nil
	return !reflect.DeepEqual(withoutProtos, &tls.Config{})
}

// webSocketTLSConfig is the TLS configuration for the callback WebSocket: the
// one the client's HTTP requests use, so both trust the same certificates and
// present the same client certificate, without ALPN because a WebSocket upgrade
// is HTTP/1.1. Nil when no TLS configuration is set.
func (c *Client) webSocketTLSConfig() *tls.Config {
	cfg := c.webSocketTLS
	if cfg == nil {
		return nil
	}
	cfg = cfg.Clone()
	cfg.NextProtos = nil
	return cfg
}

// ForwardChainExpectation allows chaining a When() call with Respond/Forward/Error.
type ForwardChainExpectation struct {
	client      *Client
	expectation Expectation
}

// WithID sets a custom expectation ID for deduplication/update.
func (f *ForwardChainExpectation) WithID(id string) *ForwardChainExpectation {
	f.expectation.ID = id
	return f
}

// WithPriority sets the expectation priority.
func (f *ForwardChainExpectation) WithPriority(priority int) *ForwardChainExpectation {
	f.expectation.Priority = priority
	return f
}

// WithPercentage makes the expectation match only that percentage (0-100) of
// otherwise-matching requests. 0 is sent, and means the expectation is never served.
func (f *ForwardChainExpectation) WithPercentage(percentage int) *ForwardChainExpectation {
	f.expectation.WithPercentage(percentage)
	return f
}

// WithResponseMode sets how MockServer selects between multiple responses
// registered via RespondMultiple (SEQUENTIAL, RANDOM, WEIGHTED, or SWITCH).
func (f *ForwardChainExpectation) WithResponseMode(mode ResponseMode) *ForwardChainExpectation {
	f.expectation.ResponseMode = mode
	return f
}

// WithResponseWeights sets the relative weights (index-aligned with the
// responses passed to RespondMultiple) used when the response mode is WEIGHTED.
func (f *ForwardChainExpectation) WithResponseWeights(weights ...int) *ForwardChainExpectation {
	f.expectation.ResponseWeights = weights
	return f
}

// WithSwitchAfter sets the number of requests served per response before
// advancing to the next one when the response mode is SWITCH.
func (f *ForwardChainExpectation) WithSwitchAfter(requests int) *ForwardChainExpectation {
	f.expectation.SwitchAfter = &requests
	return f
}

// WithMetadata sets the expectation's metadata, replacing any already set.
func (f *ForwardChainExpectation) WithMetadata(metadata map[string]any) *ForwardChainExpectation {
	f.expectation.Metadata = metadata
	return f
}

// WithMetadataEntry adds one metadata entry to the expectation.
func (f *ForwardChainExpectation) WithMetadataEntry(key string, value any) *ForwardChainExpectation {
	if f.expectation.Metadata == nil {
		f.expectation.Metadata = Metadata{}
	}
	f.expectation.Metadata[key] = value
	return f
}

// WithCrossProtocolScenario registers a cross-protocol scenario transition on
// the expectation.
func (f *ForwardChainExpectation) WithCrossProtocolScenario(scenarios ...CrossProtocolScenario) *ForwardChainExpectation {
	f.expectation.CrossProtocolScenarios = append(f.expectation.CrossProtocolScenarios, scenarios...)
	return f
}

// Respond completes the expectation with an HTTP response action.
func (f *ForwardChainExpectation) Respond(rb *ResponseBuilder) ([]Expectation, error) {
	resp := rb.Build()
	f.expectation.HttpResponse = &resp
	return f.client.Upsert(f.expectation)
}

// RespondMultiple completes the expectation with multiple HTTP responses.
// MockServer selects between them according to the response mode (set via
// WithResponseMode; defaults to SEQUENTIAL). Multiple responses take priority
// over a singular response.
func (f *ForwardChainExpectation) RespondMultiple(builders ...*ResponseBuilder) ([]Expectation, error) {
	responses := make([]*HttpResponse, len(builders))
	for i, b := range builders {
		resp := b.Build()
		responses[i] = &resp
	}
	f.expectation.HttpResponses = responses
	return f.client.Upsert(f.expectation)
}

// Forward completes the expectation with a forward action.
func (f *ForwardChainExpectation) Forward(fb *ForwardBuilder) ([]Expectation, error) {
	fwd := fb.Build()
	f.expectation.HttpForward = &fwd
	return f.client.Upsert(f.expectation)
}

// RespondTemplate completes the expectation with a response template action.
func (f *ForwardChainExpectation) RespondTemplate(tb *TemplateBuilder) ([]Expectation, error) {
	tmpl := tb.Build()
	f.expectation.HttpResponseTemplate = &tmpl
	return f.client.Upsert(f.expectation)
}

// ForwardTemplate completes the expectation with a forward template action.
func (f *ForwardChainExpectation) ForwardTemplate(tb *TemplateBuilder) ([]Expectation, error) {
	tmpl := tb.Build()
	f.expectation.HttpForwardTemplate = &tmpl
	return f.client.Upsert(f.expectation)
}

// RespondWithError completes the expectation with an error action.
func (f *ForwardChainExpectation) RespondWithError(eb *ErrorBuilder) ([]Expectation, error) {
	e := eb.Build()
	f.expectation.HttpError = &e
	return f.client.Upsert(f.expectation)
}

// RespondSse completes the expectation with a Server-Sent Events response action.
func (f *ForwardChainExpectation) RespondSse(sb *SseResponseBuilder) ([]Expectation, error) {
	resp := sb.Build()
	f.expectation.HttpSseResponse = &resp
	return f.client.Upsert(f.expectation)
}

// RespondWebSocket completes the expectation with a WebSocket response action.
func (f *ForwardChainExpectation) RespondWebSocket(wb *WebSocketResponseBuilder) ([]Expectation, error) {
	resp := wb.Build()
	f.expectation.HttpWebSocketResponse = &resp
	return f.client.Upsert(f.expectation)
}

// RespondGrpcStream completes the expectation with a gRPC streaming response action.
func (f *ForwardChainExpectation) RespondGrpcStream(gb *GrpcStreamResponseBuilder) ([]Expectation, error) {
	resp := gb.Build()
	f.expectation.GrpcStreamResponse = &resp
	return f.client.Upsert(f.expectation)
}

// RespondBinary completes the expectation with a raw binary response action.
func (f *ForwardChainExpectation) RespondBinary(bb *BinaryResponseBuilder) ([]Expectation, error) {
	resp := bb.Build()
	f.expectation.BinaryResponse = &resp
	return f.client.Upsert(f.expectation)
}

// RespondDns completes the expectation with a DNS response action.
func (f *ForwardChainExpectation) RespondDns(db *DnsResponseBuilder) ([]Expectation, error) {
	resp := db.Build()
	f.expectation.DnsResponse = &resp
	return f.client.Upsert(f.expectation)
}

// When begins building an expectation with a fluent API.
func (c *Client) When(rb *RequestBuilder, opts ...ExpectationOption) *ForwardChainExpectation {
	req := rb.Build()
	exp := Expectation{
		HttpRequest: &req,
	}
	for _, opt := range opts {
		opt(&exp)
	}
	return &ForwardChainExpectation{client: c, expectation: exp}
}

// ExpectationOption configures an expectation created via When().
type ExpectationOption func(*Expectation)

// WithTimes sets the Times on an expectation created via When().
func WithTimes(t *Times) ExpectationOption {
	return func(e *Expectation) {
		e.Times = t
	}
}

// WithTimeToLive sets the TimeToLive on an expectation created via When().
func WithTimeToLive(ttl *TimeToLive) ExpectationOption {
	return func(e *Expectation) {
		e.TimeToLive = ttl
	}
}

// WithExpectationMetadata sets the metadata on an expectation created via When().
func WithExpectationMetadata(metadata map[string]any) ExpectationOption {
	return func(e *Expectation) {
		e.Metadata = metadata
	}
}

// Upsert creates or updates one or more expectations.
func (c *Client) Upsert(expectations ...Expectation) ([]Expectation, error) {
	body, err := json.Marshal(expectations)
	if err != nil {
		return nil, fmt.Errorf("mockserver: marshal expectations: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/expectation", body, nil)
	if err != nil {
		return nil, err
	}

	if statusCode >= 400 {
		return nil, newServerError(statusCode, respBody)
	}

	var created []Expectation
	if len(respBody) > 0 {
		if err := json.Unmarshal(respBody, &created); err != nil {
			// Not all versions return JSON; fall back to returning what was sent.
			return expectations, nil
		}
	}
	return created, nil
}

// VerificationError is returned when a verification fails (HTTP 406). Its
// Message is the server's whole report, and Body is the answer's body exactly
// as the server sent it, cut at MaxErrorBody bytes.
type VerificationError struct {
	Message string
	Body    string
}

// Error returns the server's report, unchanged.
func (e *VerificationError) Error() string {
	return e.Message
}

// Verify asserts that a request matching the given builder was received
// the specified number of times. With nil times, times is left out and the
// server checks at least once.
func (c *Client) Verify(rb *RequestBuilder, times *VerificationTimes) error {
	req := rb.Build()
	v := verification{
		HttpRequest: &req,
		Times:       times,
	}

	body, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("mockserver: marshal verification: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/verify", body, nil)
	if err != nil {
		return err
	}

	if statusCode == 406 {
		return &VerificationError{Message: serverText(statusCode, respBody), Body: capped(string(respBody))}
	}
	if statusCode != 202 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// VerifyResponse asserts that a request-response pair matching the given
// builders was recorded. This verifies proxied/forwarded responses rather
// than simply whether a request was received. Pass nil for request to verify
// only the response. With nil times, times is left out and the server checks
// at least once.
func (c *Client) VerifyResponse(rb *RequestBuilder, respB *ResponseBuilder, times *VerificationTimes) error {
	v := verification{
		Times: times,
	}
	if rb != nil {
		req := rb.Build()
		v.HttpRequest = &req
	}
	if respB != nil {
		resp := respB.Build()
		v.HttpResponse = &resp
	}

	body, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("mockserver: marshal verification: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/verify", body, nil)
	if err != nil {
		return err
	}

	if statusCode == 406 {
		return &VerificationError{Message: serverText(statusCode, respBody), Body: capped(string(respBody))}
	}
	if statusCode != 202 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// VerifyZeroInteractions asserts that MockServer received no requests at all.
// It is a thin wrapper over Verify with an empty request matcher and an
// at-most-zero times constraint (matching the Java/Python/Ruby/Node clients).
func (c *Client) VerifyZeroInteractions() error {
	v := verification{
		HttpRequest: &HttpRequest{},
		Times:       &VerificationTimes{atMostSet: true},
	}

	body, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("mockserver: marshal verification: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/verify", body, nil)
	if err != nil {
		return err
	}

	if statusCode == 406 {
		return &VerificationError{Message: serverText(statusCode, respBody), Body: capped(string(respBody))}
	}
	if statusCode != 202 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// VerifySequence asserts that requests matching the given builders were received
// in the specified order.
func (c *Client) VerifySequence(builders ...*RequestBuilder) error {
	requests := make([]HttpRequest, len(builders))
	for i, b := range builders {
		requests[i] = b.Build()
	}
	v := verificationSequence{HttpRequests: requests}

	body, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("mockserver: marshal verification sequence: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/verifySequence", body, nil)
	if err != nil {
		return err
	}

	if statusCode == 406 {
		return &VerificationError{Message: serverText(statusCode, respBody), Body: capped(string(respBody))}
	}
	if statusCode != 202 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// VerifyResponseSequence asserts that request-response pairs were recorded in
// order. Requests and responses are index-aligned — each request builder at
// position i is paired with the response builder at position i. Either slice
// may contain nil entries for positions where only the request or only the
// response should be matched.
func (c *Client) VerifyResponseSequence(requestBuilders []*RequestBuilder, responseBuilders []*ResponseBuilder) error {
	var requests []HttpRequest
	if len(requestBuilders) > 0 {
		requests = make([]HttpRequest, len(requestBuilders))
		for i, b := range requestBuilders {
			if b != nil {
				requests[i] = b.Build()
			}
		}
	}

	var responses []HttpResponse
	if len(responseBuilders) > 0 {
		responses = make([]HttpResponse, len(responseBuilders))
		for i, b := range responseBuilders {
			if b != nil {
				responses[i] = b.Build()
			}
		}
	}

	v := verificationSequence{
		HttpRequests:  requests,
		HttpResponses: responses,
	}

	body, err := json.Marshal(v)
	if err != nil {
		return fmt.Errorf("mockserver: marshal verification sequence: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/verifySequence", body, nil)
	if err != nil {
		return err
	}

	if statusCode == 406 {
		return &VerificationError{Message: serverText(statusCode, respBody), Body: capped(string(respBody))}
	}
	if statusCode != 202 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// VerifyAgentRun checks one agent run's tool calls and cost
// (PUT /mockserver/llm/verifyAgentRun). It returns the verdict when the run
// passed (202). When it did not pass (406), including an INCONCLUSIVE run,
// the error is a *VerificationError whose message is the verdict's text and
// whose Body is the verdict JSON, and the decoded verdict is returned too.
// Any other answer is a *ServerError. Needs MockServer 10.0.0 or later.
func (c *Client) VerifyAgentRun(check AgentRunCheck) (AgentRunVerdict, error) {
	statusCode, respBody, err := c.sendAgentCheck("verifyAgentRun", check)
	if err != nil {
		return AgentRunVerdict{}, err
	}
	if statusCode == 406 {
		verdict, _ := decodeAgentRunVerdict(statusCode, respBody)
		return verdict, agentVerificationError(respBody)
	}
	return decodeAgentRunVerdict(statusCode, respBody)
}

// CheckAgentRun is VerifyAgentRun without the error for a run that did not
// pass: it returns the verdict for both 202 and 406, so a caller can count
// passes over many runs. Passed is true only for a 202. Any other answer is
// a *ServerError.
func (c *Client) CheckAgentRun(check AgentRunCheck) (AgentRunVerdict, error) {
	statusCode, respBody, err := c.sendAgentCheck("verifyAgentRun", check)
	if err != nil {
		return AgentRunVerdict{}, err
	}
	return decodeAgentRunVerdict(statusCode, respBody)
}

// VerifyToolCall counts the recorded calls to one tool
// (PUT /mockserver/llm/verifyToolCall). A 406 is a *VerificationError with
// the server's text; any other answer but 202 is a *ServerError.
func (c *Client) VerifyToolCall(check ToolCallCheck) (AgentCheckResult, error) {
	return c.verifyAgentResult("verifyToolCall", check)
}

// CheckToolCall is VerifyToolCall returning the result for both 202 and 406.
func (c *Client) CheckToolCall(check ToolCallCheck) (AgentCheckResult, error) {
	return c.checkAgentResult("verifyToolCall", check)
}

// VerifyCostBudget checks what a run's model calls cost
// (PUT /mockserver/llm/verifyCostBudget). A 406 is a *VerificationError with
// the server's text; any other answer but 202 is a *ServerError.
func (c *Client) VerifyCostBudget(check CostBudgetCheck) (AgentCheckResult, error) {
	return c.verifyAgentResult("verifyCostBudget", check)
}

// CheckCostBudget is VerifyCostBudget returning the result for both 202 and 406.
func (c *Client) CheckCostBudget(check CostBudgetCheck) (AgentCheckResult, error) {
	return c.checkAgentResult("verifyCostBudget", check)
}

// VerifyStructuredOutput checks a run's answers against a JSON schema
// (PUT /mockserver/llm/verifyStructuredOutput). A 406 is a
// *VerificationError with the server's text; any other answer but 202 is a
// *ServerError.
func (c *Client) VerifyStructuredOutput(check StructuredOutputCheck) (AgentCheckResult, error) {
	return c.verifyAgentResult("verifyStructuredOutput", check)
}

// CheckStructuredOutput is VerifyStructuredOutput returning the result for
// both 202 and 406.
func (c *Client) CheckStructuredOutput(check StructuredOutputCheck) (AgentCheckResult, error) {
	return c.checkAgentResult("verifyStructuredOutput", check)
}

// ExplainAgentRun summarises one agent run: its messages, tool calls and call
// graph (PUT /mockserver/llm/explainAgentRun). Any answer but 200 is a
// *ServerError.
func (c *Client) ExplainAgentRun(request AgentRunExplainRequest) (map[string]interface{}, error) {
	body, err := json.Marshal(request)
	if err != nil {
		return nil, fmt.Errorf("mockserver: marshal explainAgentRun: %w", err)
	}
	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/llm/explainAgentRun", body, nil)
	if err != nil {
		return nil, err
	}
	if statusCode != 200 {
		return nil, newServerError(statusCode, respBody)
	}
	result := map[string]interface{}{}
	if len(respBody) > 0 {
		if err := json.Unmarshal(respBody, &result); err != nil {
			return nil, fmt.Errorf("mockserver: unmarshal explainAgentRun: %w", err)
		}
	}
	return result, nil
}

// ClearType specifies what to clear.
type ClearType string

const (
	ClearAll          ClearType = "all"
	ClearLog          ClearType = "log"
	ClearExpectations ClearType = "expectations"
)

// Clear removes expectations and/or recorded requests matching the given request.
// If rb is nil, all are cleared. clearType defaults to "all" if empty.
func (c *Client) Clear(rb *RequestBuilder, clearType ClearType) error {
	var body []byte
	var err error
	if rb != nil {
		req := rb.Build()
		body, err = json.Marshal(req)
		if err != nil {
			return fmt.Errorf("mockserver: marshal clear request: %w", err)
		}
	}

	params := make(url.Values)
	if clearType != "" {
		params.Set("type", string(clearType))
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/clear", body, params)
	if err != nil {
		return err
	}
	if statusCode >= 400 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// ClearByID removes the expectation with the given ID.
func (c *Client) ClearByID(expectationID string, clearType ClearType) error {
	payload := map[string]string{"id": expectationID}
	body, err := json.Marshal(payload)
	if err != nil {
		return fmt.Errorf("mockserver: marshal clear by id: %w", err)
	}

	params := make(url.Values)
	if clearType != "" {
		params.Set("type", string(clearType))
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/clear", body, params)
	if err != nil {
		return err
	}
	if statusCode >= 400 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// Reset clears all expectations, recorded requests, and logs.
func (c *Client) Reset() error {
	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/reset", nil, nil)
	if err != nil {
		return err
	}
	if statusCode >= 400 {
		return newServerError(statusCode, respBody)
	}
	return nil
}

// RetrieveType specifies what to retrieve.
type RetrieveType string

const (
	RetrieveRequests             RetrieveType = "requests"
	RetrieveRequestResponses     RetrieveType = "request_responses"
	RetrieveRecordedExpectations RetrieveType = "recorded_expectations"
	RetrieveActiveExpectations   RetrieveType = "active_expectations"
	RetrieveLogs                 RetrieveType = "logs"
)

// RetrieveFormat specifies the response format.
type RetrieveFormat string

const (
	FormatJSON       RetrieveFormat = "json"
	FormatLogEntries RetrieveFormat = "log_entries"
	// Code-generation formats. These return MockServer SDK setup code (the
	// builder code that recreates the expectations) for the requested client
	// language, rather than JSON.
	FormatJava       RetrieveFormat = "java"
	FormatJavaScript RetrieveFormat = "javascript"
	FormatPython     RetrieveFormat = "python"
	FormatGo         RetrieveFormat = "go"
	FormatCSharp     RetrieveFormat = "csharp"
	FormatRuby       RetrieveFormat = "ruby"
	FormatRust       RetrieveFormat = "rust"
	FormatPHP        RetrieveFormat = "php"
)

// Retrieve retrieves recorded data from MockServer. The result is the raw JSON
// response body. Use the typed helpers (RetrieveActiveExpectations, etc.) for
// convenience.
func (c *Client) Retrieve(rb *RequestBuilder, retrieveType RetrieveType, format RetrieveFormat) ([]byte, error) {
	var body []byte
	var err error
	if rb != nil {
		req := rb.Build()
		body, err = json.Marshal(req)
		if err != nil {
			return nil, fmt.Errorf("mockserver: marshal retrieve filter: %w", err)
		}
	}

	params := make(url.Values)
	if retrieveType != "" {
		params.Set("type", string(retrieveType))
	}
	if format != "" {
		params.Set("format", string(format))
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/retrieve", body, params)
	if err != nil {
		return nil, err
	}
	if statusCode >= 400 {
		return nil, newServerError(statusCode, respBody)
	}
	return respBody, nil
}

// RetrieveActiveExpectations retrieves active expectations, optionally filtered.
func (c *Client) RetrieveActiveExpectations(rb *RequestBuilder) ([]Expectation, error) {
	data, err := c.Retrieve(rb, RetrieveActiveExpectations, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []Expectation
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal active expectations: %w", err)
	}
	return result, nil
}

// RetrieveRecordedRequests retrieves recorded requests, optionally filtered.
func (c *Client) RetrieveRecordedRequests(rb *RequestBuilder) ([]HttpRequest, error) {
	data, err := c.Retrieve(rb, RetrieveRequests, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []HttpRequest
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal recorded requests: %w", err)
	}
	return result, nil
}

// RetrieveRecordedExpectations retrieves recorded expectations, optionally filtered.
func (c *Client) RetrieveRecordedExpectations(rb *RequestBuilder) ([]Expectation, error) {
	data, err := c.Retrieve(rb, RetrieveRecordedExpectations, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []Expectation
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal recorded expectations: %w", err)
	}
	return result, nil
}

// RetrieveLogMessages retrieves log messages, optionally filtered.
func (c *Client) RetrieveLogMessages(rb *RequestBuilder) ([]byte, error) {
	return c.Retrieve(rb, RetrieveLogs, FormatJSON)
}

// RetrieveByID retrieves recorded data from MockServer filtered by expectation ID
// rather than by a request matcher. The result is the raw response body.
//
// For RetrieveActiveExpectations only the expectation with that ID is returned; for
// every other type the entries matching that expectation's request are returned,
// exactly as verify by expectation ID matches them. An unknown ID is rejected with a
// 400.
func (c *Client) RetrieveByID(expectationID string, retrieveType RetrieveType, format RetrieveFormat) ([]byte, error) {
	body, err := json.Marshal(map[string]string{"id": expectationID})
	if err != nil {
		return nil, fmt.Errorf("mockserver: marshal retrieve by id: %w", err)
	}

	params := make(url.Values)
	if retrieveType != "" {
		params.Set("type", string(retrieveType))
	}
	if format != "" {
		params.Set("format", string(format))
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/retrieve", body, params)
	if err != nil {
		return nil, err
	}
	if statusCode >= 400 {
		return nil, newServerError(statusCode, respBody)
	}
	return respBody, nil
}

// RetrieveActiveExpectationsByID retrieves the active expectation with the given ID.
func (c *Client) RetrieveActiveExpectationsByID(expectationID string) ([]Expectation, error) {
	data, err := c.RetrieveByID(expectationID, RetrieveActiveExpectations, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []Expectation
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal active expectations: %w", err)
	}
	return result, nil
}

// RetrieveRecordedRequestsByID retrieves the recorded requests matching the request
// of the expectation with the given ID.
func (c *Client) RetrieveRecordedRequestsByID(expectationID string) ([]HttpRequest, error) {
	data, err := c.RetrieveByID(expectationID, RetrieveRequests, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []HttpRequest
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal recorded requests: %w", err)
	}
	return result, nil
}

// RetrieveRecordedExpectationsByID retrieves the recorded expectations matching the
// request of the expectation with the given ID.
func (c *Client) RetrieveRecordedExpectationsByID(expectationID string) ([]Expectation, error) {
	data, err := c.RetrieveByID(expectationID, RetrieveRecordedExpectations, FormatJSON)
	if err != nil {
		return nil, err
	}
	if len(data) == 0 {
		return nil, nil
	}
	var result []Expectation
	if err := json.Unmarshal(data, &result); err != nil {
		return nil, fmt.Errorf("mockserver: unmarshal recorded expectations: %w", err)
	}
	return result, nil
}

// RetrieveLogMessagesByID retrieves the log messages matching the request of the
// expectation with the given ID.
func (c *Client) RetrieveLogMessagesByID(expectationID string) ([]byte, error) {
	return c.RetrieveByID(expectationID, RetrieveLogs, FormatJSON)
}

// RetrieveExpectationsAsCode retrieves the active expectations as MockServer SDK
// setup code (the builder code that recreates the expectations) in the requested
// language. The format is one of the code-generation formats (e.g. FormatJava,
// FormatJavaScript, FormatPython, FormatGo, FormatCSharp, FormatRuby, FormatRust,
// FormatPHP). The generated code is returned as a string.
func (c *Client) RetrieveExpectationsAsCode(rb *RequestBuilder, format RetrieveFormat) (string, error) {
	data, err := c.Retrieve(rb, RetrieveActiveExpectations, format)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

// RetrieveRecordedExpectationsAsCode retrieves the recorded (proxied) request/
// response pairs as MockServer SDK setup code in the requested language. The
// format is one of the code-generation formats (e.g. FormatJava, FormatGo). The
// generated code is returned as a string.
func (c *Client) RetrieveRecordedExpectationsAsCode(rb *RequestBuilder, format RetrieveFormat) (string, error) {
	data, err := c.Retrieve(rb, RetrieveRecordedExpectations, format)
	if err != nil {
		return "", err
	}
	return string(data), nil
}

// StatusResponse contains the response from the status endpoint.
type StatusResponse struct {
	Ports []int `json:"ports"`
}

// Status checks that MockServer is running and returns its listening ports.
func (c *Client) Status() (*StatusResponse, error) {
	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/status", nil, nil)
	if err != nil {
		return nil, err
	}
	if statusCode >= 400 {
		return nil, newServerError(statusCode, respBody)
	}
	var s StatusResponse
	if len(respBody) > 0 {
		if err := json.Unmarshal(respBody, &s); err != nil {
			return nil, fmt.Errorf("mockserver: unmarshal status: %w", err)
		}
	}
	return &s, nil
}

// Bind binds additional ports on the running MockServer instance.
func (c *Client) Bind(ports ...int) ([]int, error) {
	payload := map[string][]int{"ports": ports}
	body, err := json.Marshal(payload)
	if err != nil {
		return nil, fmt.Errorf("mockserver: marshal bind: %w", err)
	}

	respBody, statusCode, err := c.doRequest("PUT", "/mockserver/bind", body, nil)
	if err != nil {
		return nil, err
	}
	if statusCode >= 400 {
		return nil, newServerError(statusCode, respBody)
	}

	var result map[string][]int
	if len(respBody) > 0 {
		if err := json.Unmarshal(respBody, &result); err != nil {
			return nil, fmt.Errorf("mockserver: unmarshal bind response: %w", err)
		}
	}
	return result["ports"], nil
}

// IsRunning returns true if MockServer is reachable and responds to a status request.
func (c *Client) IsRunning() bool {
	_, err := c.Status()
	return err == nil
}

// doRequest performs an HTTP request to MockServer with a JSON content type.
func (c *Client) doRequest(method, path string, body []byte, params url.Values) ([]byte, int, error) {
	return c.doRequestWithContentType(method, path, body, params, "application/json; charset=utf-8")
}

// doRequestWithContentType performs an HTTP request to MockServer using the
// given Content-Type. The body is sent verbatim (no encoding), which is
// required for raw binary payloads such as gRPC descriptor sets.
func (c *Client) doRequestWithContentType(method, path string, body []byte, params url.Values, contentType string) ([]byte, int, error) {
	if c.tlsConfigErr != nil {
		return nil, 0, c.tlsConfigErr
	}

	u := c.baseURL + path
	if len(params) > 0 {
		u = u + "?" + params.Encode()
	}

	var bodyReader io.Reader
	if body != nil {
		bodyReader = bytes.NewReader(body)
	}

	req, err := http.NewRequest(method, u, bodyReader)
	if err != nil {
		return nil, 0, fmt.Errorf("mockserver: create request: %w", err)
	}
	req.Header.Set("Content-Type", contentType)
	// asks for MockServer's error JSON; an older server ignores it and answers in text
	req.Header.Set("Accept", "application/json")

	// Attach the control-plane bearer token (if configured) to every
	// control-plane request. All requests this client sends are control-plane
	// (/mockserver/*); the data plane is never driven through this method.
	if authorization := c.authorization(); authorization != "" {
		req.Header.Set("Authorization", authorization)
	}

	resp, err := c.httpClient.Do(req)
	if err != nil {
		return nil, 0, fmt.Errorf("mockserver: request failed: %w", err)
	}
	defer resp.Body.Close()

	respBody, err := io.ReadAll(resp.Body)
	if err != nil {
		return nil, resp.StatusCode, fmt.Errorf("mockserver: read response: %w", err)
	}

	return respBody, resp.StatusCode, nil
}
