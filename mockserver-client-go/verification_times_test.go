package mockserver

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"reflect"
	"strings"
	"testing"
)

// A struct literal has neither flag set, so before the literal rule its bounds
// were dropped and it marshalled as {}, which the server reads as exactly once.
func TestVerificationTimes_StructLiteralSendsItsBounds(t *testing.T) {
	cases := []struct {
		name  string
		times VerificationTimes
		want  map[string]interface{}
	}{
		{"at least, no upper bound", VerificationTimes{AtLeast: 3}, map[string]interface{}{"atLeast": float64(3)}},
		{"at most", VerificationTimes{AtMost: 2}, map[string]interface{}{"atLeast": float64(0), "atMost": float64(2)}},
		{"between", VerificationTimes{AtLeast: 1, AtMost: 4}, map[string]interface{}{"atLeast": float64(1), "atMost": float64(4)}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			data, err := json.Marshal(&tc.times)
			if err != nil {
				t.Fatal(err)
			}
			var got map[string]interface{}
			if err := json.Unmarshal(data, &got); err != nil {
				t.Fatal(err)
			}
			if !reflect.DeepEqual(got, tc.want) {
				t.Errorf("got %s, want %v", data, tc.want)
			}
		})
	}
}

// The zero literal could mean "never" or "not specified"; either guess is a
// false result for someone, so it is rejected rather than sent.
func TestVerificationTimes_ZeroLiteralIsRejected(t *testing.T) {
	for name, times := range map[string]*VerificationTimes{
		"zero value":     {},
		"explicit zeros": {AtLeast: 0, AtMost: 0},
	} {
		data, err := json.Marshal(times)
		if err == nil {
			t.Errorf("%s: want an error, got %s", name, data)
			continue
		}
		if !strings.Contains(err.Error(), "VerificationTimes{} is ambiguous: use Never(), ExactlyTimes(0) or AtMost(0) for never, or nil or AtLeast(1) for at least once") {
			t.Errorf("%s: unexpected error %v", name, err)
		}
	}
}

func TestVerificationTimes_ZeroLiteralFailsVerifyBeforeSending(t *testing.T) {
	client := New("127.0.0.1", 1) // never contacted: marshalling fails first
	err := client.Verify(Request().Path("/x"), &VerificationTimes{})
	if err == nil || !strings.Contains(err.Error(), "ambiguous") {
		t.Fatalf("want the ambiguity error, got %v", err)
	}
}

// The helpers keep their exact previous wire form.
func TestVerificationTimes_HelpersUnchanged(t *testing.T) {
	cases := map[string]struct {
		times *VerificationTimes
		want  string
	}{
		"AtLeast(0)":      {AtLeast(0), `{"atLeast":0}`},
		"AtMost(5)":       {AtMost(5), `{"atMost":5}`},
		"Between(0,5)":    {Between(0, 5), `{"atLeast":0,"atMost":5}`},
		"ExactlyTimes(2)": {ExactlyTimes(2), `{"atLeast":2,"atMost":2}`},
		"Never()":         {Never(), `{"atLeast":0,"atMost":0}`},
		// a helper result the caller then edits keeps the edited bound
		"AtLeast(2) then AtMost=5": {func() *VerificationTimes { v := AtLeast(2); v.AtMost = 5; return v }(), `{"atLeast":2,"atMost":5}`},
	}
	for name, tc := range cases {
		data, err := json.Marshal(tc.times)
		if err != nil {
			t.Fatal(err)
		}
		if string(data) != tc.want {
			t.Errorf("%s: got %s, want %s", name, data, tc.want)
		}
	}
}

// Sent with no times the server verifies exactly once, so nil is sent as
// atLeast 1 to mean at least once.
func TestVerify_NilTimesSendsAtLeastOnce(t *testing.T) {
	var bodies []map[string]interface{}
	ts := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		var m map[string]interface{}
		_ = json.Unmarshal(data, &m)
		bodies = append(bodies, m)
		w.WriteHeader(http.StatusAccepted)
	}))
	defer ts.Close()
	client := NewFromURL(ts.URL)

	if err := client.Verify(Request().Path("/x"), nil); err != nil {
		t.Fatal(err)
	}
	if err := client.VerifyResponse(nil, Response().StatusCode(200), nil); err != nil {
		t.Fatal(err)
	}
	want := map[string]interface{}{"atLeast": float64(1)}
	for i, body := range bodies {
		if !reflect.DeepEqual(body["times"], want) {
			t.Errorf("call %d: times = %v, want %v", i, body["times"], want)
		}
	}
	if len(bodies) != 2 {
		t.Fatalf("expected 2 calls, got %d", len(bodies))
	}
}
