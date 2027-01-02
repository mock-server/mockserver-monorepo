using System.Text.Json;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// Declaratively rewrites a forwarded request: the <c>requestModifier</c> of <see cref="HttpOverrideForwardedRequest"/>.
/// </summary>
public sealed class HttpRequestModifier
{
    [JsonPropertyName("path")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public PathModifier? Path { get; set; }

    [JsonPropertyName("queryStringParameters")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public MultiValueModifier? QueryStringParameters { get; set; }

    [JsonPropertyName("headers")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public MultiValueModifier? Headers { get; set; }

    [JsonPropertyName("cookies")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public CookiesModifier? Cookies { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}

/// <summary>
/// Declaratively rewrites a response: the <c>responseModifier</c> of <see cref="HttpOverrideForwardedRequest"/>
/// and <see cref="HttpTemplate"/>. <see cref="Modifiers"/> is an ordered chain, each applied to the previous one's
/// output; <see cref="JsonPatch"/> (RFC 6902) and <see cref="JsonMergePatch"/> (RFC 7386) rewrite a JSON body.
/// </summary>
public sealed class HttpResponseModifier
{
    [JsonPropertyName("headers")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public MultiValueModifier? Headers { get; set; }

    [JsonPropertyName("cookies")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public CookiesModifier? Cookies { get; set; }

    [JsonPropertyName("condition")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public HttpResponseModifierCondition? Condition { get; set; }

    [JsonPropertyName("modifiers")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public List<HttpResponseModifier>? Modifiers { get; set; }

    [JsonPropertyName("jsonPatch")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public List<JsonElement>? JsonPatch { get; set; }

    [JsonPropertyName("jsonMergePatch")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public JsonElement? JsonMergePatch { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}

/// <summary>Applies an <see cref="HttpResponseModifier"/> only when every set field holds.</summary>
public sealed class HttpResponseModifierCondition
{
    [JsonPropertyName("statusCode")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? StatusCode { get; set; }

    /// <summary>A status class such as <c>2xx</c> or <c>5xx</c>.</summary>
    [JsonPropertyName("statusCodeRange")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? StatusCodeRange { get; set; }

    [JsonPropertyName("responseHasHeader")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? ResponseHasHeader { get; set; }

    [JsonPropertyName("requestHasHeader")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? RequestHasHeader { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}

/// <summary>Rewrites the forwarded request path with a regex substitution.</summary>
public sealed class PathModifier
{
    [JsonPropertyName("regex")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Regex { get; set; }

    [JsonPropertyName("substitution")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Substitution { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}

/// <summary>Adds, replaces or removes multi-valued headers or query parameters.</summary>
public sealed class MultiValueModifier
{
    [JsonPropertyName("add")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Dictionary<string, List<string>>? Add { get; set; }

    [JsonPropertyName("replace")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Dictionary<string, List<string>>? Replace { get; set; }

    [JsonPropertyName("remove")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public List<string>? Remove { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}

/// <summary>Adds, replaces or removes single-valued cookies.</summary>
public sealed class CookiesModifier
{
    [JsonPropertyName("add")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Dictionary<string, string>? Add { get; set; }

    [JsonPropertyName("replace")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Dictionary<string, string>? Replace { get; set; }

    [JsonPropertyName("remove")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public List<string>? Remove { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}
