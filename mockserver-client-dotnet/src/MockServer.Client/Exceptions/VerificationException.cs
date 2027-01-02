using System.Text.Json;

namespace MockServer.Client.Exceptions;

/// <summary>
/// Thrown when a MockServer verification fails (HTTP 406).
/// </summary>
public class VerificationException : MockServerClientException
{
    public VerificationException(string message) : base(message) { }

    /// <summary>A failed verification with MockServer's <paramref name="message"/> and the answer's <paramref name="body"/>.</summary>
    public VerificationException(string message, string? body) : base(message)
    {
        Body = body;
    }

    /// <summary>
    /// The response body as MockServer sent it, cut to <see cref="MockServerServerException.MaxErrorBody"/>
    /// characters when longer, or null when the exception was not made from an answer.
    /// </summary>
    public string? Body { get; }

    /// <summary>A 406 from a verification: the message is MockServer's text, as <see cref="MockServerServerException.FromResponse"/> reads it.</summary>
    public static VerificationException FromResponse(string? body)
        => new(MockServerServerException.ServerText(406, body), MockServerServerException.Cap(body ?? ""));

    /// <summary>
    /// A 406 from an agent-run check: the message is the verdict's <c>text</c> when that is a JSON string,
    /// else the whole body, else <c>HTTP 406</c>.
    /// </summary>
    public static VerificationException FromVerdict(string? body)
    {
        body ??= "";
        string? text = null;
        if (body.TrimStart().StartsWith("{", StringComparison.Ordinal))
        {
            try
            {
                using var doc = JsonDocument.Parse(body);
                if (doc.RootElement.ValueKind == JsonValueKind.Object
                    && doc.RootElement.TryGetProperty("text", out var value)
                    && value.ValueKind == JsonValueKind.String)
                    text = value.GetString();
            }
            catch (JsonException)
            {
                // not JSON: the body is used as sent
            }
        }
        var message = text ?? (body.Length == 0 ? "HTTP 406" : body);
        return new VerificationException(MockServerServerException.Cap(message), MockServerServerException.Cap(body));
    }
}
