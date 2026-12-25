package mockserver

import (
	"encoding/json"
	"errors"
)

// VerificationTimes controls how many times a request should have been received.
// Build one with AtLeast, AtMost, Between, ExactlyTimes or Never. A struct
// literal with a non-zero field means what its fields say:
// VerificationTimes{AtLeast: 3} is "at least 3", with no upper bound, and
// VerificationTimes{AtMost: 2} is "at most 2". The zero literal,
// VerificationTimes{} or VerificationTimes{AtLeast: 0, AtMost: 0}, is rejected
// when sent, because it could mean "never" or "not specified": use Never(),
// ExactlyTimes(0) or AtMost(0) for never, or nil or AtLeast(1) for at least once.
//
// The atLeastSet/atMostSet flags, set by the helpers, distinguish an explicit
// bound of 0 (which must be serialized) from an unset bound (which must be
// omitted). This matters for VerifyZeroInteractions, where atMost is explicitly 0.
type VerificationTimes struct {
	AtLeast int `json:"-"`
	AtMost  int `json:"-"`

	atLeastSet bool
	atMostSet  bool
}

// errAmbiguousVerificationTimes is returned when the zero literal is sent.
var errAmbiguousVerificationTimes = errors.New("VerificationTimes{} is ambiguous: use Never(), ExactlyTimes(0) or AtMost(0) for never, or nil or AtLeast(1) for at least once")

// MarshalJSON serializes the bounds that were set by a helper or are non-zero.
// The server reads a missing bound as unbounded, so a zero bound in a struct
// literal is left out. The all-zero literal is an error.
func (v VerificationTimes) MarshalJSON() ([]byte, error) {
	if !v.atLeastSet && !v.atMostSet && v.AtLeast == 0 && v.AtMost == 0 {
		return nil, errAmbiguousVerificationTimes
	}
	m := make(map[string]int, 2)
	if v.atLeastSet || v.AtLeast != 0 {
		m["atLeast"] = v.AtLeast
	}
	if v.atMostSet || v.AtMost != 0 {
		m["atMost"] = v.AtMost
	}
	return json.Marshal(m)
}

// Never returns a VerificationTimes requiring that no request matched.
func Never() *VerificationTimes {
	return ExactlyTimes(0)
}

// AtLeast returns a VerificationTimes requiring at least n matches.
func AtLeast(n int) *VerificationTimes {
	return &VerificationTimes{AtLeast: n, atLeastSet: true}
}

// AtMost returns a VerificationTimes requiring at most n matches.
func AtMost(n int) *VerificationTimes {
	return &VerificationTimes{AtMost: n, atMostSet: true}
}

// Between returns a VerificationTimes requiring between min and max matches.
func Between(min, max int) *VerificationTimes {
	return &VerificationTimes{AtLeast: min, AtMost: max, atLeastSet: true, atMostSet: true}
}

// ExactlyTimes returns a VerificationTimes requiring exactly n matches.
func ExactlyTimes(n int) *VerificationTimes {
	return &VerificationTimes{AtLeast: n, AtMost: n, atLeastSet: true, atMostSet: true}
}

// verification is the internal representation sent to the verify endpoint.
type verification struct {
	HttpRequest  *HttpRequest       `json:"httpRequest,omitempty"`
	HttpResponse *HttpResponse      `json:"httpResponse,omitempty"`
	Times        *VerificationTimes `json:"times,omitempty"`
}

// verificationSequence is the internal representation sent to the verifySequence endpoint.
type verificationSequence struct {
	HttpRequests  []HttpRequest  `json:"httpRequests,omitempty"`
	HttpResponses []HttpResponse `json:"httpResponses,omitempty"`
}
