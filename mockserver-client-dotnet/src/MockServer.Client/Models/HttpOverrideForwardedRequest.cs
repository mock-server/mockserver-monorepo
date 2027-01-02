using System.Text.Json;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// Represents an override-forwarded-request action for MockServer. The matched request is
/// forwarded after applying <see cref="HttpRequest"/> as a request override (host/port/scheme,
/// headers, body), and the response returned to the caller is produced by
/// <see cref="ResponseTemplate"/> rather than the upstream response.
/// Mirrors <c>org.mockserver.model.HttpOverrideForwardedRequest</c>; the request-override
/// field is serialised as <c>httpRequest</c> on the wire.
/// </summary>
public sealed class HttpOverrideForwardedRequest
{
    /// <summary>
    /// The request override applied before forwarding. Serialised as <c>httpRequest</c>
    /// (matching the server-side <c>@JsonAlias("httpRequest")</c> on <c>requestOverride</c>).
    /// </summary>
    [JsonPropertyName("httpRequest")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpRequest? HttpRequest { get; set; }

    /// <summary>
    /// A static response returned to the caller instead of forwarding upstream. Serialised as
    /// <c>httpResponse</c> — the second <c>oneOf</c> variant of the server's
    /// <c>httpOverrideForwardedRequest.json</c> schema (<c>httpRequest</c> + <c>httpResponse</c>).
    /// </summary>
    [JsonPropertyName("httpResponse")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpResponse? HttpResponse { get; set; }

    /// <summary>
    /// The request override under its current name, which the server writes on retrieve. The schema accepts
    /// either this group (<see cref="RequestOverride"/>, <see cref="RequestModifier"/>, <see cref="ResponseOverride"/>,
    /// <see cref="ResponseModifier"/>, <see cref="ResponseTemplate"/>) or the legacy <see cref="HttpRequest"/> and
    /// <see cref="HttpResponse"/>, not both.
    /// </summary>
    [JsonPropertyName("requestOverride")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpRequest? RequestOverride { get; set; }

    [JsonPropertyName("requestModifier")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpRequestModifier? RequestModifier { get; set; }

    [JsonPropertyName("responseOverride")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpResponse? ResponseOverride { get; set; }

    [JsonPropertyName("responseModifier")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpResponseModifier? ResponseModifier { get; set; }

    [JsonPropertyName("responseTemplate")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpTemplate? ResponseTemplate { get; set; }

    [JsonPropertyName("delay")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Delay? Delay { get; set; }

    /// <summary>Marks this as the primary action when the expectation configures more than one.</summary>
    [JsonPropertyName("primary")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? Primary { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}
