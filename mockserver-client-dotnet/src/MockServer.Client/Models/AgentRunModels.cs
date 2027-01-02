using System.Text.Json;
using System.Text.Json.Serialization;

namespace MockServer.Client.Models;

// ---------------------------------------------------------------------------
// Per-run agent checks under /mockserver/llm/: verifyAgentRun, verifyToolCall,
// verifyCostBudget, verifyStructuredOutput and explainAgentRun. Every request
// property is optional: a null one is left out and MockServer applies its
// default, and a set one is sent as written, so "", 0 and an empty list are sent.
// ---------------------------------------------------------------------------

/// <summary>
/// Writes a caller's JSON value (an anonymous object, a dictionary or a <see cref="JsonElement"/>)
/// with its keys exactly as written: the client's camel-case naming policy is not applied to it.
/// </summary>
internal sealed class VerbatimJsonConverter : JsonConverter<object>
{
    private static readonly JsonSerializerOptions Verbatim = new();

    public override object? Read(ref Utf8JsonReader reader, Type typeToConvert, JsonSerializerOptions options)
    {
        using var document = JsonDocument.ParseValue(ref reader);
        return document.RootElement.Clone();
    }

    public override void Write(Utf8JsonWriter writer, object value, JsonSerializerOptions options)
        => JsonSerializer.Serialize(writer, value, value.GetType(), Verbatim);
}

/// <summary>
/// One agent run: the recorded requests whose header, query parameter or cookie
/// <see cref="Name"/> carries exactly <see cref="Value"/>. <see cref="Source"/> is
/// <c>header</c>, <c>queryParameter</c> or <c>cookie</c>.
/// </summary>
public sealed class AgentRun
{
    [JsonPropertyName("source")]
    public string? Source { get; set; }

    [JsonPropertyName("name")]
    public string? Name { get; set; }

    [JsonPropertyName("value")]
    public string? Value { get; set; }

    /// <summary>The run whose requests carry header <paramref name="name"/> with <paramref name="value"/>.</summary>
    public static AgentRun Header(string name, string value) => new() { Source = "header", Name = name, Value = value };

    /// <summary>The run whose requests carry query parameter <paramref name="name"/> with <paramref name="value"/>.</summary>
    public static AgentRun QueryParameter(string name, string value) => new() { Source = "queryParameter", Name = name, Value = value };

    /// <summary>The run whose requests carry cookie <paramref name="name"/> with <paramref name="value"/>.</summary>
    public static AgentRun Cookie(string name, string value) => new() { Source = "cookie", Name = name, Value = value };
}

/// <summary>
/// One tool an agent run should call. <see cref="Arguments"/> is any JSON value (an
/// anonymous object, a dictionary or a <see cref="JsonElement"/>): an object the
/// call's arguments must contain, or a body matcher. Its keys are sent exactly as
/// written.
/// </summary>
public sealed class ExpectedTool
{
    [JsonPropertyName("name")]
    public string? Name { get; set; }

    [JsonPropertyName("arguments")]
    [JsonConverter(typeof(VerbatimJsonConverter))]
    public object? Arguments { get; set; }

    [JsonPropertyName("minCalls")]
    public int? MinCalls { get; set; }

    [JsonPropertyName("maxCalls")]
    public int? MaxCalls { get; set; }
}

/// <summary>
/// The body of <c>PUT /mockserver/llm/verifyAgentRun</c>. <see cref="Order"/> is STRICT, IN_ORDER or ANY_ORDER.
/// A null <see cref="ExpectedTools"/> is left out; an empty list is sent as <c>[]</c>, and with
/// <see cref="Order"/> STRICT it means the run must make no tool calls.
/// </summary>
public sealed class AgentRunCheck
{
    [JsonPropertyName("provider")]
    public string? Provider { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }

    [JsonPropertyName("order")]
    public string? Order { get; set; }

    [JsonPropertyName("expectedTools")]
    public List<ExpectedTool>? ExpectedTools { get; set; }

    [JsonPropertyName("maxToolCalls")]
    public int? MaxToolCalls { get; set; }

    [JsonPropertyName("maxCostUsd")]
    public double? MaxCostUsd { get; set; }

    /// <summary>Only model calls whose path matches this, exactly or as a regex.</summary>
    [JsonPropertyName("path")]
    public string? Path { get; set; }

    [JsonPropertyName("model")]
    public string? Model { get; set; }
}

/// <summary>The body of <c>PUT /mockserver/llm/verifyToolCall</c>.</summary>
public sealed class ToolCallCheck
{
    [JsonPropertyName("provider")]
    public string? Provider { get; set; }

    [JsonPropertyName("toolName")]
    public string? ToolName { get; set; }

    [JsonPropertyName("argumentsRegex")]
    public string? ArgumentsRegex { get; set; }

    [JsonPropertyName("atLeast")]
    public int? AtLeast { get; set; }

    [JsonPropertyName("atMost")]
    public int? AtMost { get; set; }

    /// <summary>Only model calls whose path matches this, exactly or as a regex.</summary>
    [JsonPropertyName("path")]
    public string? Path { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }
}

/// <summary>The body of <c>PUT /mockserver/llm/verifyCostBudget</c>.</summary>
public sealed class CostBudgetCheck
{
    [JsonPropertyName("provider")]
    public string? Provider { get; set; }

    [JsonPropertyName("maxCostUsd")]
    public double? MaxCostUsd { get; set; }

    [JsonPropertyName("model")]
    public string? Model { get; set; }

    /// <summary>Only model calls whose path matches this, exactly or as a regex.</summary>
    [JsonPropertyName("path")]
    public string? Path { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }
}

/// <summary>
/// The body of <c>PUT /mockserver/llm/verifyStructuredOutput</c>. <see cref="Schema"/> is a
/// JSON schema, as any JSON value or as its text. Its keys are sent exactly as written.
/// </summary>
public sealed class StructuredOutputCheck
{
    [JsonPropertyName("provider")]
    public string? Provider { get; set; }

    [JsonPropertyName("schema")]
    [JsonConverter(typeof(VerbatimJsonConverter))]
    public object? Schema { get; set; }

    /// <summary>Only model calls whose path matches this, exactly or as a regex.</summary>
    [JsonPropertyName("path")]
    public string? Path { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }
}

/// <summary>The body of <c>PUT /mockserver/llm/explainAgentRun</c>.</summary>
public sealed class AgentRunExplainRequest
{
    [JsonPropertyName("provider")]
    public string? Provider { get; set; }

    /// <summary>Only model calls whose path matches this, exactly or as a regex.</summary>
    [JsonPropertyName("path")]
    public string? Path { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }
}

/// <summary>What MockServer saw of the run.</summary>
public sealed class AgentRunObserved
{
    [JsonPropertyName("modelCalls")]
    public int ModelCalls { get; set; }

    [JsonPropertyName("toolCallCount")]
    public int ToolCallCount { get; set; }

    [JsonPropertyName("toolCalls")]
    public List<string> ToolCalls { get; set; } = new();

    [JsonPropertyName("costUsd")]
    public double? CostUsd { get; set; }

    [JsonPropertyName("costLowUsd")]
    public double? CostLowUsd { get; set; }

    [JsonPropertyName("priceSource")]
    public string? PriceSource { get; set; }

    [JsonPropertyName("pricesAsOf")]
    public string? PricesAsOf { get; set; }
}

/// <summary>One problem MockServer found. A newer server may send a <see cref="Kind"/> this client does not know.</summary>
public sealed class AgentRunProblem
{
    [JsonPropertyName("kind")]
    public string? Kind { get; set; }

    [JsonPropertyName("location")]
    public string? Location { get; set; }

    [JsonPropertyName("expected")]
    public string? Expected { get; set; }

    [JsonPropertyName("found")]
    public string? Found { get; set; }

    [JsonPropertyName("message")]
    public string? Message { get; set; }

    [JsonPropertyName("hint")]
    public string? Hint { get; set; }

    [JsonPropertyName("schemaProblems")]
    public JsonElement? SchemaProblems { get; set; }
}

/// <summary>
/// MockServer's verdict on an agent run. <see cref="Result"/> is PASS, FAIL or INCONCLUSIVE,
/// or a value a newer server sends. <see cref="Passed"/> is true only when MockServer answered
/// 202: an INCONCLUSIVE run is not a pass. <see cref="Text"/> is the verdict worded for a failure
/// message. <see cref="Raw"/> is the body as sent, with every field this client does not know.
/// </summary>
public sealed class AgentRunVerdict
{
    /// <summary>The HTTP status MockServer answered with: 202 or 406.</summary>
    [JsonIgnore]
    public int StatusCode { get; set; }

    /// <summary>True only for a 202.</summary>
    [JsonIgnore]
    public bool Passed { get; set; }

    /// <summary>The verdict JSON as MockServer sent it.</summary>
    [JsonIgnore]
    public JsonElement Raw { get; set; }

    [JsonPropertyName("result")]
    public string? Result { get; set; }

    [JsonPropertyName("run")]
    public AgentRun? Run { get; set; }

    [JsonPropertyName("summary")]
    public string? Summary { get; set; }

    [JsonPropertyName("text")]
    public string? Text { get; set; }

    [JsonPropertyName("observed")]
    public AgentRunObserved? Observed { get; set; }

    [JsonPropertyName("problems")]
    public List<AgentRunProblem> Problems { get; set; } = new();
}

/// <summary>
/// The answer to a tool-call, cost-budget or structured-output check. <see cref="Passed"/> is
/// true only when MockServer answered 202. <see cref="Result"/>, <see cref="Summary"/>,
/// <see cref="Text"/> and <see cref="Problems"/> are the verdict's own fields, as in an
/// <see cref="AgentRunVerdict"/>; <see cref="Body"/> is the whole JSON as sent, with the check's own fields.
/// </summary>
public sealed class AgentCheckResult
{
    /// <summary>The HTTP status MockServer answered with: 202 or 406.</summary>
    [JsonIgnore]
    public int StatusCode { get; set; }

    /// <summary>True only for a 202.</summary>
    [JsonIgnore]
    public bool Passed { get; set; }

    /// <summary>PASS, FAIL or INCONCLUSIVE, or a value a newer server sends.</summary>
    [JsonPropertyName("result")]
    public string? Result { get; set; }

    [JsonPropertyName("summary")]
    public string? Summary { get; set; }

    [JsonPropertyName("text")]
    public string? Text { get; set; }

    [JsonPropertyName("problems")]
    public List<AgentRunProblem> Problems { get; set; } = new();

    /// <summary>MockServer's JSON, as sent.</summary>
    [JsonIgnore]
    public JsonElement Body { get; set; }
}
