package mockserver

import (
	"encoding/json"
	"fmt"
	"strings"
	"unicode/utf8"
)

// ServerError is an error answer from MockServer: the request reached it and
// was refused, or failed inside it. Error returns the server's own text,
// unchanged; with a body that is not MockServer's error JSON (an older
// server, or a proxy in between) it is the body as sent, or an older
// server's JSON "message" or "error". Match on Kind and Status, not on the
// wording, which may improve. Find it with errors.As.
//
// A failed verification is a *VerificationError, a failure to reach
// MockServer is returned wrapped from net/http, and an argument the client
// cannot send is a plain error.
type ServerError struct {
	// Status is the HTTP status code of the answer.
	Status int
	// Kind is the error's kind, such as "INVALID_EXPECTATION", or "" when the
	// body is not MockServer's error JSON. A newer server may send a kind this
	// client does not know, so treat an unknown kind by its status.
	Kind string
	// Problems lists each problem the server found, in its order.
	Problems []ServerErrorProblem
	// Fix says what to do about the error, in the server's words, or "".
	Fix string
	// Body is the response body exactly as the server sent it, cut at
	// MaxErrorBody bytes.
	Body string

	message string
}

// ServerErrorProblem is one problem in a ServerError: where it is and what is
// wrong there. Any field may be empty.
type ServerErrorProblem struct {
	Kind string `json:"kind,omitempty"`
	// SchemaType is the kind of schema that found the problem, such as "JSON_SCHEMA".
	SchemaType string `json:"schemaType,omitempty"`
	// Keyword is the schema keyword that failed, such as "type".
	Keyword  string `json:"keyword,omitempty"`
	Location string `json:"location,omitempty"`
	Pointer  string `json:"pointer,omitempty"`
	Message  string `json:"message,omitempty"`
	Hint     string `json:"hint,omitempty"`
	Expected string `json:"expected,omitempty"`
	Found    string `json:"found,omitempty"`
}

func (e *ServerError) Error() string {
	return e.message
}

// MaxErrorBody is the most bytes of a message or body a ServerError keeps; a
// longer one is cut at a character boundary and marked.
const MaxErrorBody = 1048576

const truncatedMarker = "\n[truncated by the client]"

func capped(value string) string {
	if len(value) <= MaxErrorBody {
		return value
	}
	cut := MaxErrorBody
	for cut > 0 && !utf8.RuneStart(value[cut]) {
		cut--
	}
	return value[:cut] + truncatedMarker
}

func newServerError(status int, respBody []byte) *ServerError {
	serverError := parseServerError(status, respBody)
	serverError.Body = capped(serverError.Body)
	serverError.message = capped(serverError.message)
	return serverError
}

func parseServerError(status int, respBody []byte) *ServerError {
	body := string(respBody)
	serverError := &ServerError{Status: status, Body: body, Problems: []ServerErrorProblem{}}
	var fields map[string]json.RawMessage
	if strings.HasPrefix(strings.TrimSpace(body), "{") && json.Unmarshal(respBody, &fields) == nil {
		serverError.Kind = jsonString(fields["kind"])
		serverError.Fix = jsonString(fields["fix"])
		var problems []json.RawMessage
		if json.Unmarshal(fields["problems"], &problems) == nil {
			for _, raw := range problems {
				var problem ServerErrorProblem
				if json.Unmarshal(raw, &problem) == nil {
					serverError.Problems = append(serverError.Problems, problem)
				}
			}
		}
		for _, field := range []string{"text", "message", "error"} {
			if text, ok := jsonStringOk(fields[field]); ok {
				serverError.message = text
				return serverError
			}
		}
	}
	if body != "" {
		serverError.message = body
	} else {
		serverError.message = fmt.Sprintf("HTTP %d", status)
	}
	return serverError
}

// serverText is the server's text for an answer, as a ServerError's Error gives it.
func serverText(status int, respBody []byte) string {
	return newServerError(status, respBody).Error()
}

func jsonString(raw json.RawMessage) string {
	text, _ := jsonStringOk(raw)
	return text
}

func jsonStringOk(raw json.RawMessage) (string, bool) {
	var text string
	if len(raw) == 0 || json.Unmarshal(raw, &text) != nil {
		return "", false
	}
	return text, true
}
