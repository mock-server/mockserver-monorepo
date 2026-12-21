using System.Text.Json;
using System.Text.Json.Nodes;
using FluentAssertions;
using MockServer.Client.Llm;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// <c>completion.generate</c> (issue #3066) against the server schema's wire shape
/// (httpLlmResponse.json): number-typed distribution and TTFT fields, an integer seed,
/// and unset optional fields omitted.
/// </summary>
public class LlmCompletionGenerationTests
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        Converters = { new HttpRequestConverter() }
    };

    private const string FullGenerateJson =
        "{\"outputTokens\":{\"median\":200,\"sigma\":0.7,\"min\":5}," +
        "\"tokensPerSecond\":{\"median\":60,\"sigma\":0.25,\"min\":10}," +
        "\"ttft\":{\"baseMs\":150,\"msPerKiloInputTokens\":40,\"jitter\":0.15}," +
        "\"seed\":42}";

    private static CompletionGeneration FullGeneration() => CompletionGeneration.Create()
        .WithOutputTokens(LogNormal.Create().WithMedian(200).WithSigma(0.7).WithMin(5))
        .WithTokensPerSecond(LogNormal.Create().WithMedian(60).WithSigma(0.25).WithMin(10))
        .WithTtft(Ttft.Create().WithBaseMs(150).WithMsPerKiloInputTokens(40).WithJitter(0.15))
        .WithSeed(42);

    [Fact]
    public void Generate_SerializesToExactSchemaJson()
    {
        JsonSerializer.Serialize(FullGeneration(), JsonOptions).Should().Be(FullGenerateJson);
    }

    [Fact]
    public void Generate_OnBuiltExpectation_SerializesUnderCompletion()
    {
        var expectation = LlmMockBuilder.LlmMock("/v1/chat/completions")
            .WithProvider(Provider.OPENAI)
            .WithModel("gpt-4o")
            .RespondingWith(Completion.Create().Stream().WithGenerate(FullGeneration()))
            .Build();

        var expected = JsonNode.Parse(
            "{\"httpRequest\":{\"method\":\"POST\",\"path\":\"/v1/chat/completions\"}," +
            "\"httpLlmResponse\":{\"provider\":\"OPENAI\",\"model\":\"gpt-4o\"," +
            "\"completion\":{\"streaming\":true,\"generate\":" + FullGenerateJson + "}}}");
        var actual = JsonNode.Parse(JsonSerializer.Serialize(expectation, JsonOptions));

        JsonNode.DeepEquals(expected, actual).Should().BeTrue($"got: {actual!.ToJsonString()}");
    }

    [Fact]
    public void Generate_UnsetFieldsAreOmitted()
    {
        JsonSerializer.Serialize(CompletionGeneration.Create(), JsonOptions).Should().Be("{}");
        JsonSerializer.Serialize(
                CompletionGeneration.Create().WithOutputTokens(LogNormal.Create().WithMedian(120)), JsonOptions)
            .Should().Be("{\"outputTokens\":{\"median\":120}}");
        JsonSerializer.Serialize(Ttft.Create().WithBaseMs(0), JsonOptions).Should().Be("{\"baseMs\":0}");
        JsonSerializer.Serialize(Completion.Create().WithText("hi"), JsonOptions)
            .Should().NotContain("generate");
    }

    [Fact]
    public void Generate_DeserializesSchemaFormWithoutLoss()
    {
        // Fractional and integral spellings of number-typed fields, as the Java server emits them.
        var json = "{\"provider\":\"ANTHROPIC\",\"completion\":{\"generate\":" +
                   "{\"outputTokens\":{\"median\":200.0,\"sigma\":0.7,\"min\":5.5}," +
                   "\"tokensPerSecond\":{\"median\":60,\"sigma\":0,\"min\":1}," +
                   "\"ttft\":{\"baseMs\":150.25,\"msPerKiloInputTokens\":40,\"jitter\":1}," +
                   "\"seed\":9007199254740993}}}";

        var model = JsonSerializer.Deserialize<HttpLlmResponse>(json, JsonOptions)!;

        var generate = model.Completion!.Generate!;
        generate.OutputTokens!.Median.Should().Be(200.0);
        generate.OutputTokens.Sigma.Should().Be(0.7);
        generate.OutputTokens.Min.Should().Be(5.5);
        generate.TokensPerSecond!.Median.Should().Be(60);
        generate.TokensPerSecond.Sigma.Should().Be(0);
        generate.TokensPerSecond.Min.Should().Be(1);
        generate.Ttft!.BaseMs.Should().Be(150.25);
        generate.Ttft.MsPerKiloInputTokens.Should().Be(40);
        generate.Ttft.Jitter.Should().Be(1);
        generate.Seed.Should().Be(9007199254740993L);

        var reserialized = JsonNode.Parse(JsonSerializer.Serialize(model, JsonOptions))!;
        var gen = reserialized["completion"]!["generate"]!;
        gen["seed"]!.ToJsonString().Should().Be("9007199254740993");
        gen["ttft"]!["baseMs"]!.GetValue<double>().Should().Be(150.25);
        gen["outputTokens"]!["min"]!.GetValue<double>().Should().Be(5.5);
    }

    [Fact]
    public void Generate_FullExpectation_RoundTripsThroughExpectationModel()
    {
        var json = "{\"httpRequest\":{\"method\":\"POST\",\"path\":\"/v1/messages\"}," +
                   "\"httpLlmResponse\":{\"provider\":\"ANTHROPIC\",\"completion\":{\"streaming\":true," +
                   "\"generate\":" + FullGenerateJson + "}}}";

        var model = JsonSerializer.Deserialize<Expectation>(json, JsonOptions)!;
        var reserialized = JsonSerializer.Serialize(model, JsonOptions);

        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(reserialized))
            .Should().BeTrue($"got: {reserialized}");
    }

    [Fact]
    public void LogNormal_RejectsValuesOutsideSchemaRange()
    {
        ((Action)(() => LogNormal.Create().WithMedian(0))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithMedian(100_001))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithSigma(-0.1))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithSigma(double.PositiveInfinity))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithSigma(double.NaN))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithMin(-1))).Should().Throw<ArgumentException>();
        ((Action)(() => LogNormal.Create().WithMin(100_001))).Should().Throw<ArgumentException>();

        LogNormal.Create().WithMedian(100_000).WithSigma(0).WithMin(0).Median.Should().Be(100_000);
    }

    [Fact]
    public void TokensPerSecond_RejectsMedianOrMinAboveRateMaximum()
    {
        ((Action)(() => CompletionGeneration.Create()
            .WithTokensPerSecond(LogNormal.Create().WithMedian(10_001)))).Should().Throw<ArgumentException>();
        ((Action)(() => CompletionGeneration.Create()
            .WithTokensPerSecond(LogNormal.Create().WithMedian(50).WithMin(10_001)))).Should().Throw<ArgumentException>();

        CompletionGeneration.Create()
            .WithTokensPerSecond(LogNormal.Create().WithMedian(10_000))
            .TokensPerSecond!.Median.Should().Be(10_000);
        CompletionGeneration.Create()
            .WithOutputTokens(LogNormal.Create().WithMedian(50_000))
            .OutputTokens!.Median.Should().Be(50_000);
    }

    [Fact]
    public void Ttft_RejectsValuesOutsideSchemaRange()
    {
        ((Action)(() => Ttft.Create().WithBaseMs(-1))).Should().Throw<ArgumentException>();
        ((Action)(() => Ttft.Create().WithBaseMs(1_000_001))).Should().Throw<ArgumentException>();
        ((Action)(() => Ttft.Create().WithMsPerKiloInputTokens(-1))).Should().Throw<ArgumentException>();
        ((Action)(() => Ttft.Create().WithMsPerKiloInputTokens(1_000_001))).Should().Throw<ArgumentException>();
        ((Action)(() => Ttft.Create().WithJitter(1.01))).Should().Throw<ArgumentException>();
        ((Action)(() => Ttft.Create().WithJitter(-0.01))).Should().Throw<ArgumentException>();
    }
}
