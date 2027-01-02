using System.Text.Json;

namespace MockServer.Client.Exceptions;

/// <summary>
/// An error answer from MockServer: the request reached it and was refused, or failed inside it. The message is
/// MockServer's own text, unchanged: its error JSON's <c>text</c> (or an older server's JSON <c>message</c> or
/// <c>error</c>), else the body as sent (an older server answers in text), else <c>HTTP &lt;status&gt;</c> for an
/// empty body. Match on <see cref="Kind"/> and <see cref="Status"/>, not on the wording, which may improve.
/// </summary>
public class MockServerServerException : MockServerClientException
{
    private MockServerServerException(int status, string? kind, IReadOnlyList<MockServerProblem> problems, string? fix,
        string body, string message) : base(message)
    {
        Status = status;
        Kind = kind;
        Problems = problems;
        Fix = fix;
        Body = body;
    }

    /// <summary>The HTTP status code.</summary>
    public int Status { get; }

    /// <summary>
    /// The error's kind, such as <c>INVALID_EXPECTATION</c>, or null when the body is not MockServer's error JSON.
    /// A newer server may send a kind this client does not know: treat it by its status.
    /// </summary>
    public string? Kind { get; }

    /// <summary>Each problem MockServer listed, in its order; empty when it listed none.</summary>
    public IReadOnlyList<MockServerProblem> Problems { get; }

    /// <summary>What to do about the error, in MockServer's words, or null.</summary>
    public string? Fix { get; }

    /// <summary>The response body as MockServer sent it, cut to <see cref="MaxErrorBody"/> characters when longer.</summary>
    public string Body { get; }

    /// <summary>The most characters of an error's body, and of its message, that are kept; a longer one is cut and marked.</summary>
    public const int MaxErrorBody = 1048576;

    private const string Truncated = "\n[truncated by the client]";

    internal static string Cap(string value)
    {
        if (value.Length <= MaxErrorBody)
        {
            return value;
        }
        // never keep half of a surrogate pair
        var end = char.IsHighSurrogate(value[MaxErrorBody - 1]) ? MaxErrorBody - 1 : MaxErrorBody;
        return value.Substring(0, end) + Truncated;
    }

    /// <summary>The error for an answer with this status and body.</summary>
    public static MockServerServerException FromResponse(int status, string? body)
    {
        body ??= "";
        string? text = null, kind = null, fix = null;
        var problems = new List<MockServerProblem>();
        if (body.TrimStart().StartsWith("{", StringComparison.Ordinal))
        {
            try
            {
                using var doc = JsonDocument.Parse(body);
                var root = doc.RootElement;
                if (root.ValueKind == JsonValueKind.Object)
                {
                    text = Text(root, "text") ?? Text(root, "message") ?? Text(root, "error");
                    kind = Text(root, "kind");
                    fix = Text(root, "fix");
                    if (root.TryGetProperty("problems", out var items) && items.ValueKind == JsonValueKind.Array)
                    {
                        foreach (var item in items.EnumerateArray())
                        {
                            if (item.ValueKind == JsonValueKind.Object)
                                problems.Add(new MockServerProblem(Text(item, "kind"), Text(item, "schemaType"),
                                    Text(item, "keyword"), Text(item, "location"), Text(item, "pointer"),
                                    Text(item, "message"), Text(item, "hint"), Text(item, "expected"),
                                    Text(item, "found")));
                        }
                    }
                }
            }
            catch (JsonException)
            {
                // not JSON: the body is used as sent
            }
        }
        var message = text ?? (body.Length == 0 ? $"HTTP {status}" : body);
        return new MockServerServerException(status, kind, problems, fix, Cap(body), Cap(message));
    }

    /// <summary>MockServer's text for this answer: the message <see cref="FromResponse"/> gives.</summary>
    public static string ServerText(int status, string? body) => FromResponse(status, body).Message;

    private static string? Text(JsonElement element, string name)
        => element.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() : null;
}

/// <summary>One problem in a MockServer error: where it is and what is wrong there. Any field may be null.</summary>
public sealed class MockServerProblem
{
    internal MockServerProblem(string? kind, string? schemaType, string? keyword, string? location, string? pointer,
        string? message, string? hint, string? expected, string? found)
    {
        Kind = kind;
        SchemaType = schemaType;
        Keyword = keyword;
        Location = location;
        Pointer = pointer;
        Message = message;
        Hint = hint;
        Expected = expected;
        Found = found;
    }

    public string? Kind { get; }

    /// <summary>The JSON schema type being checked, such as <c>Expectation</c>.</summary>
    public string? SchemaType { get; }

    /// <summary>The JSON schema keyword that failed, such as <c>required</c>.</summary>
    public string? Keyword { get; }

    public string? Location { get; }
    public string? Pointer { get; }
    public string? Message { get; }
    public string? Hint { get; }
    public string? Expected { get; }
    public string? Found { get; }

    public override string ToString() => (Location == null ? "" : Location + ": ") + Message;
}
