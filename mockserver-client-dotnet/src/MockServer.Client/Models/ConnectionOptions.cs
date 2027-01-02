using System.Text.Json;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// Connection-level options for a response action.
/// </summary>
public sealed class ConnectionOptions
{
    [JsonPropertyName("closeSocket")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? CloseSocket { get; set; }

    [JsonPropertyName("contentLengthHeaderOverride")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? ContentLengthHeaderOverride { get; set; }

    [JsonPropertyName("suppressContentLengthHeader")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? SuppressContentLengthHeader { get; set; }

    [JsonPropertyName("suppressConnectionHeader")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? SuppressConnectionHeader { get; set; }

    [JsonPropertyName("keepAliveOverride")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public bool? KeepAliveOverride { get; set; }

    /// <summary>Sends the body in chunks of this many bytes.</summary>
    [JsonPropertyName("chunkSize")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public int? ChunkSize { get; set; }

    /// <summary>Pause between body chunks when <see cref="ChunkSize"/> is set.</summary>
    [JsonPropertyName("chunkDelay")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Delay? ChunkDelay { get; set; }

    /// <summary>Wait this long before closing the socket when <see cref="CloseSocket"/> is set.</summary>
    [JsonPropertyName("closeSocketDelay")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public Delay? CloseSocketDelay { get; set; }

    [JsonExtensionData]
    [JsonInclude]
    internal Dictionary<string, JsonElement>? UnknownFields { get; set; }
}
