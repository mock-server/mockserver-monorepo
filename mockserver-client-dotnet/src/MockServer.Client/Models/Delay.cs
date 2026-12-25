using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

/// <summary>
/// Represents a delay to apply before returning a response.
/// </summary>
public sealed class Delay
{
    [JsonPropertyName("timeUnit")]
    public TimeUnit TimeUnit { get; set; } = TimeUnit.MILLISECONDS;

    [JsonPropertyName("value")]
    public long Value { get; set; }

    /// <summary>
    /// Template rendered against the request whose output is the delay in milliseconds; the server falls back
    /// to <see cref="Value"/> and <see cref="TimeUnit"/> when it is not a number. The server accepts VELOCITY and MUSTACHE.
    /// </summary>
    [JsonPropertyName("template")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public string? Template { get; set; }

    [JsonPropertyName("templateType")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    [JsonConverter(typeof(JsonStringEnumConverter))]
    public TemplateType? TemplateType { get; set; }

    /// <summary>A variable delay drawn from a distribution in place of the fixed <see cref="Value"/>.</summary>
    [JsonPropertyName("distribution")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public DelayDistribution? Distribution { get; set; }
}

/// <summary>
/// Distribution of a variable delay, in milliseconds: UNIFORM uses <see cref="Min"/> and <see cref="Max"/>,
/// LOG_NORMAL <see cref="Median"/> and <see cref="P99"/>, GAUSSIAN <see cref="Mean"/> and <see cref="StdDev"/>.
/// </summary>
public sealed class DelayDistribution
{
    [JsonPropertyName("type")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    [JsonConverter(typeof(JsonStringEnumConverter))]
    public DelayDistributionType? Type { get; set; }

    [JsonPropertyName("min")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? Min { get; set; }

    [JsonPropertyName("max")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? Max { get; set; }

    [JsonPropertyName("median")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? Median { get; set; }

    [JsonPropertyName("p99")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? P99 { get; set; }

    [JsonPropertyName("mean")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? Mean { get; set; }

    [JsonPropertyName("stdDev")]
    [JsonIgnore(Condition = JsonIgnoreCondition.WhenWritingNull)]
    public long? StdDev { get; set; }
}

[JsonConverter(typeof(JsonStringEnumConverter))]
public enum DelayDistributionType
{
    UNIFORM,
    LOG_NORMAL,
    GAUSSIAN
}

/// <summary>
/// Time unit for delays (matches MockServer's Java TimeUnit names).
/// </summary>
[JsonConverter(typeof(JsonStringEnumConverter))]
public enum TimeUnit
{
    MILLISECONDS,
    SECONDS,
    MINUTES,
    HOURS,
    DAYS
}
