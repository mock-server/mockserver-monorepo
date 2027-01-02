package mockserver

import (
	"encoding/json"
	"errors"
)

// The JSON methods that keep the members a model has no field for; see
// unknownFields. A model decodes with encoding/json and keepUnknownTree.

func (c CrossProtocolScenario) MarshalJSON() ([]byte, error) {
	type plain CrossProtocolScenario
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *CrossProtocolScenario) unknownMembers() *unknownFields { return &c.unknown }

func (t Times) MarshalJSON() ([]byte, error) {
	type plain Times
	return marshalWithUnknown(plain(t), t.unknown)
}

func (t *Times) unknownMembers() *unknownFields { return &t.unknown }

func (t TimeToLive) MarshalJSON() ([]byte, error) {
	type plain TimeToLive
	return marshalWithUnknown(plain(t), t.unknown)
}

func (t *TimeToLive) unknownMembers() *unknownFields { return &t.unknown }

func (h HttpChaosProfile) MarshalJSON() ([]byte, error) {
	type plain HttpChaosProfile
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpChaosProfile) unknownMembers() *unknownFields { return &h.unknown }

func (r RateLimit) MarshalJSON() ([]byte, error) {
	type plain RateLimit
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *RateLimit) unknownMembers() *unknownFields { return &r.unknown }

func (h HttpForwardWithFallback) MarshalJSON() ([]byte, error) {
	type plain HttpForwardWithFallback
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpForwardWithFallback) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpForwardValidateAction) MarshalJSON() ([]byte, error) {
	type plain HttpForwardValidateAction
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpForwardValidateAction) unknownMembers() *unknownFields { return &h.unknown }

func (g GrpcBidiRule) MarshalJSON() ([]byte, error) {
	type plain GrpcBidiRule
	return marshalWithUnknown(plain(g), g.unknown)
}

func (g *GrpcBidiRule) unknownMembers() *unknownFields { return &g.unknown }

func (g GrpcBidiResponse) MarshalJSON() ([]byte, error) {
	type plain GrpcBidiResponse
	return marshalWithUnknown(plain(g), g.unknown)
}

func (g *GrpcBidiResponse) unknownMembers() *unknownFields { return &g.unknown }

func (a AfterAction) MarshalJSON() ([]byte, error) {
	type plain AfterAction
	return marshalWithUnknown(plain(a), a.unknown)
}

func (a *AfterAction) unknownMembers() *unknownFields { return &a.unknown }

func (e ExpectationStep) MarshalJSON() ([]byte, error) {
	type plain ExpectationStep
	return marshalWithUnknown(plain(e), e.unknown)
}

func (e *ExpectationStep) unknownMembers() *unknownFields { return &e.unknown }

func (c CaptureRule) MarshalJSON() ([]byte, error) {
	type plain CaptureRule
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *CaptureRule) unknownMembers() *unknownFields { return &c.unknown }

func (r RecoverAfter) MarshalJSON() ([]byte, error) {
	type plain RecoverAfter
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *RecoverAfter) unknownMembers() *unknownFields { return &r.unknown }

func (d DelayDistribution) MarshalJSON() ([]byte, error) {
	type plain DelayDistribution
	return marshalWithUnknown(plain(d), d.unknown)
}

func (d *DelayDistribution) unknownMembers() *unknownFields { return &d.unknown }

func (h HeadersModifier) MarshalJSON() ([]byte, error) {
	type plain HeadersModifier
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HeadersModifier) unknownMembers() *unknownFields { return &h.unknown }

func (q QueryParametersModifier) MarshalJSON() ([]byte, error) {
	type plain QueryParametersModifier
	return marshalWithUnknown(plain(q), q.unknown)
}

func (q *QueryParametersModifier) unknownMembers() *unknownFields { return &q.unknown }

func (c CookiesModifier) MarshalJSON() ([]byte, error) {
	type plain CookiesModifier
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *CookiesModifier) unknownMembers() *unknownFields { return &c.unknown }

func (p PathModifier) MarshalJSON() ([]byte, error) {
	type plain PathModifier
	return marshalWithUnknown(plain(p), p.unknown)
}

func (p *PathModifier) unknownMembers() *unknownFields { return &p.unknown }

func (r RequestModifier) MarshalJSON() ([]byte, error) {
	type plain RequestModifier
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *RequestModifier) unknownMembers() *unknownFields { return &r.unknown }

func (r ResponseModifier) MarshalJSON() ([]byte, error) {
	type plain ResponseModifier
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *ResponseModifier) unknownMembers() *unknownFields { return &r.unknown }

func (r ResponseModifierCondition) MarshalJSON() ([]byte, error) {
	type plain ResponseModifierCondition
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *ResponseModifierCondition) unknownMembers() *unknownFields { return &r.unknown }

func (h HttpResponse) MarshalJSON() ([]byte, error) {
	type plain HttpResponse
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpResponse) unknownMembers() *unknownFields { return &h.unknown }

func (d Delay) MarshalJSON() ([]byte, error) {
	type plain Delay
	return marshalWithUnknown(plain(d), d.unknown)
}

func (d *Delay) unknownMembers() *unknownFields { return &d.unknown }

func (c ConnectionOptions) MarshalJSON() ([]byte, error) {
	type plain ConnectionOptions
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *ConnectionOptions) unknownMembers() *unknownFields { return &c.unknown }

func (s SocketAddress) MarshalJSON() ([]byte, error) {
	type plain SocketAddress
	return marshalWithUnknown(plain(s), s.unknown)
}

func (s *SocketAddress) unknownMembers() *unknownFields { return &s.unknown }

func (j Jwt) MarshalJSON() ([]byte, error) {
	type plain Jwt
	return marshalWithUnknown(plain(j), j.unknown)
}

func (j *Jwt) unknownMembers() *unknownFields { return &j.unknown }

func (c ClientCertificateMatcher) MarshalJSON() ([]byte, error) {
	type plain ClientCertificateMatcher
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *ClientCertificateMatcher) unknownMembers() *unknownFields { return &c.unknown }

func (x X509Certificate) MarshalJSON() ([]byte, error) {
	type plain X509Certificate
	return marshalWithUnknown(plain(x), x.unknown)
}

func (x *X509Certificate) unknownMembers() *unknownFields { return &x.unknown }

func (h HttpForward) MarshalJSON() ([]byte, error) {
	type plain HttpForward
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpForward) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpOverrideForwardedRequest) MarshalJSON() ([]byte, error) {
	type plain HttpOverrideForwardedRequest
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpOverrideForwardedRequest) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpError) MarshalJSON() ([]byte, error) {
	type plain HttpError
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpError) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpClassCallback) MarshalJSON() ([]byte, error) {
	type plain HttpClassCallback
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpClassCallback) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpObjectCallback) MarshalJSON() ([]byte, error) {
	type plain HttpObjectCallback
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpObjectCallback) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpTemplate) MarshalJSON() ([]byte, error) {
	type plain HttpTemplate
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpTemplate) unknownMembers() *unknownFields { return &h.unknown }

func (h HttpSseResponse) MarshalJSON() ([]byte, error) {
	type plain HttpSseResponse
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpSseResponse) unknownMembers() *unknownFields { return &h.unknown }

func (s SseEvent) MarshalJSON() ([]byte, error) {
	type plain SseEvent
	return marshalWithUnknown(plain(s), s.unknown)
}

func (s *SseEvent) unknownMembers() *unknownFields { return &s.unknown }

func (h HttpWebSocketResponse) MarshalJSON() ([]byte, error) {
	type plain HttpWebSocketResponse
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpWebSocketResponse) unknownMembers() *unknownFields { return &h.unknown }

func (w WebSocketMessage) MarshalJSON() ([]byte, error) {
	type plain WebSocketMessage
	return marshalWithUnknown(plain(w), w.unknown)
}

func (w *WebSocketMessage) unknownMembers() *unknownFields { return &w.unknown }

func (w WebSocketMatcher) MarshalJSON() ([]byte, error) {
	type plain WebSocketMatcher
	return marshalWithUnknown(plain(w), w.unknown)
}

func (w *WebSocketMatcher) unknownMembers() *unknownFields { return &w.unknown }

func (g GrpcStreamResponse) MarshalJSON() ([]byte, error) {
	type plain GrpcStreamResponse
	return marshalWithUnknown(plain(g), g.unknown)
}

func (g *GrpcStreamResponse) unknownMembers() *unknownFields { return &g.unknown }

func (g GrpcStreamMessage) MarshalJSON() ([]byte, error) {
	type plain GrpcStreamMessage
	return marshalWithUnknown(plain(g), g.unknown)
}

func (g *GrpcStreamMessage) unknownMembers() *unknownFields { return &g.unknown }

func (b BinaryResponse) MarshalJSON() ([]byte, error) {
	type plain BinaryResponse
	return marshalWithUnknown(plain(b), b.unknown)
}

func (b *BinaryResponse) unknownMembers() *unknownFields { return &b.unknown }

func (d DnsResponse) MarshalJSON() ([]byte, error) {
	type plain DnsResponse
	return marshalWithUnknown(plain(d), d.unknown)
}

func (d *DnsResponse) unknownMembers() *unknownFields { return &d.unknown }

func (h HttpLlmResponse) MarshalJSON() ([]byte, error) {
	type plain HttpLlmResponse
	return marshalWithUnknown(plain(h), h.unknown)
}

func (h *HttpLlmResponse) unknownMembers() *unknownFields { return &h.unknown }

func (c Completion) MarshalJSON() ([]byte, error) {
	type plain Completion
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *Completion) unknownMembers() *unknownFields { return &c.unknown }

func (t ToolUse) MarshalJSON() ([]byte, error) {
	type plain ToolUse
	return marshalWithUnknown(plain(t), t.unknown)
}

func (t *ToolUse) unknownMembers() *unknownFields { return &t.unknown }

func (u Usage) MarshalJSON() ([]byte, error) {
	type plain Usage
	return marshalWithUnknown(plain(u), u.unknown)
}

func (u *Usage) unknownMembers() *unknownFields { return &u.unknown }

func (s StreamingPhysics) MarshalJSON() ([]byte, error) {
	type plain StreamingPhysics
	return marshalWithUnknown(plain(s), s.unknown)
}

func (s *StreamingPhysics) unknownMembers() *unknownFields { return &s.unknown }

func (c CompletionGeneration) MarshalJSON() ([]byte, error) {
	type plain CompletionGeneration
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *CompletionGeneration) unknownMembers() *unknownFields { return &c.unknown }

func (l LogNormal) MarshalJSON() ([]byte, error) {
	type plain LogNormal
	return marshalWithUnknown(plain(l), l.unknown)
}

func (l *LogNormal) unknownMembers() *unknownFields { return &l.unknown }

func (t Ttft) MarshalJSON() ([]byte, error) {
	type plain Ttft
	return marshalWithUnknown(plain(t), t.unknown)
}

func (t *Ttft) unknownMembers() *unknownFields { return &t.unknown }

func (e EmbeddingResponse) MarshalJSON() ([]byte, error) {
	type plain EmbeddingResponse
	return marshalWithUnknown(plain(e), e.unknown)
}

func (e *EmbeddingResponse) unknownMembers() *unknownFields { return &e.unknown }

func (r RerankResponse) MarshalJSON() ([]byte, error) {
	type plain RerankResponse
	return marshalWithUnknown(plain(r), r.unknown)
}

func (r *RerankResponse) unknownMembers() *unknownFields { return &r.unknown }

func (m ModerationResponse) MarshalJSON() ([]byte, error) {
	type plain ModerationResponse
	return marshalWithUnknown(plain(m), m.unknown)
}

func (m *ModerationResponse) unknownMembers() *unknownFields { return &m.unknown }

func (c ContentFilterResponse) MarshalJSON() ([]byte, error) {
	type plain ContentFilterResponse
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *ContentFilterResponse) unknownMembers() *unknownFields { return &c.unknown }

func (c ConversationPredicates) MarshalJSON() ([]byte, error) {
	type plain ConversationPredicates
	return marshalWithUnknown(plain(c), c.unknown)
}

func (c *ConversationPredicates) unknownMembers() *unknownFields { return &c.unknown }

func (n NormalizationOptions) MarshalJSON() ([]byte, error) {
	type plain NormalizationOptions
	return marshalWithUnknown(plain(n), n.unknown)
}

func (n *NormalizationOptions) unknownMembers() *unknownFields { return &n.unknown }

func (o OpenAPIExpectation) MarshalJSON() ([]byte, error) {
	type plain OpenAPIExpectation
	return marshalWithUnknown(plain(o), o.unknown)
}

func (o *OpenAPIExpectation) unknownMembers() *unknownFields { return &o.unknown }

func (e *Expectation) unknownMembers() *unknownFields { return &e.unknown }

func (h *HttpRequest) unknownMembers() *unknownFields { return &h.unknown }

func (m *MatcherValue) unknownMembers() *unknownFields { return &m.unknown }

func (d *DnsRecord) unknownMembers() *unknownFields { return &d.unknown }

// UnmarshalJSON keeps the members OpenAPIExpectation has no field for.
func (o *OpenAPIExpectation) UnmarshalJSON(data []byte) error {
	type plain OpenAPIExpectation
	if err := json.Unmarshal(data, (*plain)(o)); err != nil {
		var typeErr *json.UnmarshalTypeError
		if errors.As(err, &typeErr) {
			typeErr.Struct = "OpenAPIExpectation" // not the local type's name
		}
		return err
	}
	keepUnknownTree(data, o)
	return nil
}
