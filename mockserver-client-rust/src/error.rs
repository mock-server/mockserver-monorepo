use std::fmt;

/// Result type alias using [`Error`].
pub type Result<T> = std::result::Result<T, Error>;

/// Errors returned by the MockServer client.
///
/// An error answer from MockServer is [`Error::Server`], except a failed
/// verification (406), which is [`Error::VerificationFailure`]. A call the
/// client cannot make is [`Error::InvalidRequest`], and a failure to reach
/// MockServer is [`Error::Transport`].
#[derive(Debug)]
#[non_exhaustive]
pub enum Error {
    /// A verification failed (HTTP 406). It reads as MockServer's whole
    /// report (it derefs to `str`), and keeps the body as sent.
    VerificationFailure(VerificationError),
    /// A call the client could not turn into a request, such as a blank id or
    /// an invalid filter. MockServer's own 400 is [`Error::Server`].
    InvalidRequest(String),
    /// No longer returned: a 403 from MockServer is [`Error::Server`].
    #[deprecated(since = "10.0.0", note = "MockServer's error answers are Error::Server; match its status or kind")]
    FeatureDisabled(String),
    /// No longer returned: a 404 from MockServer is [`Error::Server`].
    #[deprecated(since = "10.0.0", note = "MockServer's error answers are Error::Server; match its status or kind")]
    NotFound(String),
    /// No longer returned: an unexpected status from MockServer is [`Error::Server`].
    #[deprecated(since = "10.0.0", note = "MockServer's error answers are Error::Server; match its status or kind")]
    UnexpectedStatus { status: u16, body: String },
    /// MockServer answered with an error: it refused the request, or failed
    /// inside. Its message is MockServer's own text.
    Server(Box<ServerError>),
    /// A network or transport error from reqwest.
    Transport(reqwest::Error),
    /// Failed to serialize or deserialize JSON.
    Json(serde_json::Error),
    /// A payload could not be decoded, e.g. a paused stream frame body that is
    /// not valid Base64. The underlying decoder error is available via
    /// [`std::error::Error::source`]; its concrete type is unspecified and may
    /// change.
    Decode(Box<dyn std::error::Error + Send + Sync>),
}

impl Error {
    /// The error answer from MockServer, if this is one.
    pub fn server_error(&self) -> Option<&ServerError> {
        match self {
            Error::Server(e) => Some(e),
            _ => None,
        }
    }
}

/// An error answer from MockServer.
///
/// The client asks for MockServer's error JSON, so `kind`, `problems` and
/// `fix` say what went wrong and what to do. An older MockServer answers in
/// text: then `kind` and `fix` are `None` and `problems` is empty. Match on
/// `kind` and `status`, not on the wording, which may improve.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct ServerError {
    /// The HTTP status code.
    pub status: u16,
    /// The error's kind, such as `INVALID_EXPECTATION`. A newer server may
    /// send a kind this client does not know: treat it by its status.
    pub kind: Option<String>,
    /// Each problem MockServer listed, in its order.
    pub problems: Vec<Problem>,
    /// What to do about the error, in MockServer's words.
    pub fix: Option<String>,
    /// The response body as MockServer sent it, cut to [`MAX_ERROR_BODY`]
    /// bytes when longer.
    pub body: String,
    message: String,
}

/// One problem in an error: where it is and what is wrong there.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
#[non_exhaustive]
pub struct Problem {
    pub kind: Option<String>,
    /// The JSON schema type being checked, such as `Expectation`.
    pub schema_type: Option<String>,
    /// The JSON schema keyword that failed, such as `required`.
    pub keyword: Option<String>,
    pub location: Option<String>,
    pub pointer: Option<String>,
    pub message: Option<String>,
    pub hint: Option<String>,
    pub expected: Option<String>,
    pub found: Option<String>,
}

/// The most bytes of an error's body, and of its message, that a
/// [`ServerError`] keeps; a longer one is cut and marked.
pub const MAX_ERROR_BODY: usize = 1_048_576;

const TRUNCATED: &str = "\n[truncated by the client]";

fn cap(mut value: String) -> String {
    if value.len() > MAX_ERROR_BODY {
        let mut end = MAX_ERROR_BODY;
        while !value.is_char_boundary(end) {
            end -= 1;
        }
        value.truncate(end);
        value.push_str(TRUNCATED);
    }
    value
}

impl ServerError {
    /// The error for an answer with this status and body. Its message is the
    /// error JSON's `text` (or an older server's JSON `message` or `error`),
    /// else the body as sent, else `HTTP <status>` for an empty body.
    pub fn from_response(status: u16, body: impl Into<String>) -> Self {
        let body = body.into();
        let json = error_json(&body);
        let string = |field: &str| {
            json.as_ref()
                .and_then(|j| j.get(field))
                .and_then(|v| v.as_str())
                .map(str::to_string)
        };
        let message = string("text")
            .or_else(|| string("message"))
            .or_else(|| string("error"))
            .unwrap_or_else(|| {
                if body.is_empty() {
                    format!("HTTP {status}")
                } else {
                    body.clone()
                }
            });
        let problems = json
            .as_ref()
            .and_then(|j| j.get("problems"))
            .and_then(|p| p.as_array())
            .map(|items| {
                items
                    .iter()
                    .filter(|item| item.is_object())
                    .map(|item| Problem {
                        kind: text_field(item, "kind"),
                        schema_type: text_field(item, "schemaType"),
                        keyword: text_field(item, "keyword"),
                        location: text_field(item, "location"),
                        pointer: text_field(item, "pointer"),
                        message: text_field(item, "message"),
                        hint: text_field(item, "hint"),
                        expected: text_field(item, "expected"),
                        found: text_field(item, "found"),
                    })
                    .collect()
            })
            .unwrap_or_default();
        ServerError {
            status,
            kind: string("kind"),
            problems,
            fix: string("fix"),
            message: cap(message),
            body: cap(body),
        }
    }

    /// MockServer's text: the same as the error's `Display`.
    pub fn message(&self) -> &str {
        &self.message
    }
}

/// A failed verification (HTTP 406). It derefs to its message, MockServer's
/// report, so it reads like the `String` this variant used to carry; `body`
/// is the answer's body as sent, cut to [`MAX_ERROR_BODY`] bytes when longer.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct VerificationError {
    /// The response body as MockServer sent it.
    pub body: String,
    message: String,
}

impl VerificationError {
    /// A 406 from a verification: its message is the server's text, read as
    /// [`ServerError::from_response`] reads it.
    pub fn from_response(body: impl Into<String>) -> Self {
        let body = body.into();
        let message = ServerError::from_response(406, body.as_str()).message;
        VerificationError { message, body: cap(body) }
    }

    /// A 406 from an agent-run check: its message is the verdict's `text`
    /// when that is a JSON string, else the whole body, else `HTTP 406`.
    pub fn from_verdict(body: impl Into<String>) -> Self {
        let body = body.into();
        let text = error_json(&body)
            .and_then(|json| json.get("text").and_then(|v| v.as_str()).map(str::to_string));
        let message = match text {
            Some(text) => text,
            None if body.is_empty() => "HTTP 406".to_string(),
            None => body.clone(),
        };
        VerificationError { message: cap(message), body: cap(body) }
    }

    /// MockServer's report: the same as the error's `Display`.
    pub fn message(&self) -> &str {
        &self.message
    }
}

impl std::ops::Deref for VerificationError {
    type Target = str;

    fn deref(&self) -> &str {
        &self.message
    }
}

impl AsRef<str> for VerificationError {
    fn as_ref(&self) -> &str {
        &self.message
    }
}

impl PartialEq<str> for VerificationError {
    fn eq(&self, other: &str) -> bool {
        self.message == other
    }
}

impl PartialEq<&str> for VerificationError {
    fn eq(&self, other: &&str) -> bool {
        self.message == *other
    }
}

impl PartialEq<String> for VerificationError {
    fn eq(&self, other: &String) -> bool {
        &self.message == other
    }
}

impl From<VerificationError> for String {
    fn from(e: VerificationError) -> String {
        e.message
    }
}

impl fmt::Display for VerificationError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for VerificationError {}

fn error_json(body: &str) -> Option<serde_json::Map<String, serde_json::Value>> {
    if !body.trim_start().starts_with('{') {
        return None;
    }
    match serde_json::from_str::<serde_json::Value>(body) {
        Ok(serde_json::Value::Object(map)) => Some(map),
        _ => None,
    }
}

fn text_field(item: &serde_json::Value, field: &str) -> Option<String> {
    item.get(field).and_then(|v| v.as_str()).map(str::to_string)
}

impl fmt::Display for ServerError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for ServerError {}

impl fmt::Display for Error {
    #[allow(deprecated)]
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Error::VerificationFailure(e) => write!(f, "{e}"),
            Error::InvalidRequest(msg) => write!(f, "invalid request: {msg}"),
            Error::FeatureDisabled(msg) => f.write_str(msg),
            Error::NotFound(msg) => f.write_str(msg),
            Error::UnexpectedStatus { status, body } => {
                write!(f, "unexpected HTTP {status}: {body}")
            }
            Error::Server(e) => write!(f, "{e}"),
            Error::Transport(e) => write!(f, "transport error: {e}"),
            Error::Json(e) => write!(f, "JSON error: {e}"),
            Error::Decode(e) => write!(f, "decode error: {e}"),
        }
    }
}

impl std::error::Error for Error {
    fn source(&self) -> Option<&(dyn std::error::Error + 'static)> {
        match self {
            Error::Transport(e) => Some(e),
            Error::Json(e) => Some(e),
            Error::Decode(e) => Some(e.as_ref()),
            _ => None,
        }
    }
}

impl From<reqwest::Error> for Error {
    fn from(e: reqwest::Error) -> Self {
        Error::Transport(e)
    }
}

impl From<serde_json::Error> for Error {
    fn from(e: serde_json::Error) -> Self {
        Error::Json(e)
    }
}

impl From<ServerError> for Error {
    fn from(e: ServerError) -> Self {
        Error::Server(Box::new(e))
    }
}
