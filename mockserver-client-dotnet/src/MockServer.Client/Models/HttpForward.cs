using System.Text.Json;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// Represents an HTTP forward action for MockServer.
/// </summary>
public sealed class HttpForward
{
    [JsonPropertyName("host")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Host { get; set; }

    [JsonPropertyName("port")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? Port { get; set; }

    [JsonPropertyName("scheme")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Scheme { get; set; }

    /// <summary>
    /// Optional delay applied before the request is forwarded. Mirrors the server's
    /// <c>httpForward.json</c> <c>delay</c> property.
    /// </summary>
    [JsonPropertyName("delay")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Delay? Delay { get; set; }

    /// <summary>Marks this as the primary action when the expectation configures more than one.</summary>
    [JsonPropertyName("primary")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? Primary { get; set; }

    /// <summary>
    /// Creates a new HttpForward builder.
    /// </summary>
    public static HttpForwardBuilder Forward() => new();

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}
