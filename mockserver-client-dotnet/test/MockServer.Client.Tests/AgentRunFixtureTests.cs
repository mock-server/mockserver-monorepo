using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using FluentAssertions;
using MockServer.Client.Exceptions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// Every case in test-fixtures/agent-runs: the typed request sends exactly the fixture's JSON, and the
/// answer decodes as a verdict, a failed verification or a server error.
/// </summary>
public class AgentRunFixtureTests
{
    private sealed class StubHandler : HttpMessageHandler
    {
        private readonly int _status;
        private readonly string _body;

        public StubHandler(int status, string body)
        {
            _status = status;
            _body = body;
        }

        public HttpMethod? Method { get; private set; }
        public string? Path { get; private set; }
        public string? Body { get; private set; }

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Method = request.Method;
            Path = request.RequestUri!.AbsolutePath;
            Body = request.Content == null ? null : await request.Content.ReadAsStringAsync(cancellationToken);
            return new HttpResponseMessage((HttpStatusCode)_status)
            {
                Content = new StringContent(_body, Encoding.UTF8, "application/json")
            };
        }
    }

    public static IEnumerable<object[]> Fixtures()
        => Directory.GetFiles(Path.Combine(AppContext.BaseDirectory, "agent-run-fixtures"), "*.json")
            .OrderBy(path => path, StringComparer.Ordinal)
            .Select(path => new object[] { Path.GetFileNameWithoutExtension(path) });

    private static JsonElement Load(string name)
        => JsonDocument.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "agent-run-fixtures", name + ".json"))).RootElement;

    private static (MockServerClient Client, StubHandler Handler) Answering(JsonElement fixture)
    {
        var response = fixture.GetProperty("response");
        var handler = new StubHandler(response.GetProperty("status").GetInt32(), response.GetProperty("json").GetRawText());
        return (new MockServerClient("http://localhost:1080", new HttpClient(handler)), handler);
    }

    private static T Typed<T>(JsonElement fixture)
        => fixture.GetProperty("request").GetProperty("body").Deserialize<T>()!;

    /// <summary>Decodes the fixture's body into the typed request and calls the check (or verify) form.</summary>
    private static object Call(MockServerClient client, JsonElement fixture, bool verify)
        => fixture.GetProperty("request").GetProperty("path").GetString() switch
        {
            "/mockserver/llm/verifyAgentRun" => verify ? client.VerifyAgentRun(Typed<AgentRunCheck>(fixture)) : client.CheckAgentRun(Typed<AgentRunCheck>(fixture)),
            "/mockserver/llm/verifyToolCall" => verify ? client.VerifyToolCall(Typed<ToolCallCheck>(fixture)) : client.CheckToolCall(Typed<ToolCallCheck>(fixture)),
            "/mockserver/llm/verifyCostBudget" => verify ? client.VerifyCostBudget(Typed<CostBudgetCheck>(fixture)) : client.CheckCostBudget(Typed<CostBudgetCheck>(fixture)),
            "/mockserver/llm/verifyStructuredOutput" => verify ? client.VerifyStructuredOutput(Typed<StructuredOutputCheck>(fixture)) : client.CheckStructuredOutput(Typed<StructuredOutputCheck>(fixture)),
            "/mockserver/llm/explainAgentRun" => client.ExplainAgentRun(Typed<AgentRunExplainRequest>(fixture)),
            var other => throw new InvalidOperationException($"no client call for {other}")
        };

    private static bool SameJson(string? actual, JsonElement expected)
        => JsonNode.DeepEquals(JsonNode.Parse(actual!), JsonNode.Parse(expected.GetRawText()));

    /// <summary>The message an error answer surfaces: its text, else the raw body.</summary>
    private static string VerdictText(JsonElement json)
        => json.TryGetProperty("text", out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString()!
            : json.GetRawText();

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void CheckForm_SendsTheFixtureBody_AndDecodesTheAnswer(string name)
    {
        var fixture = Load(name);
        var (client, handler) = Answering(fixture);
        var status = fixture.GetProperty("response").GetProperty("status").GetInt32();
        var json = fixture.GetProperty("response").GetProperty("json");

        object? result = null;
        Exception? error = null;
        try { result = Call(client, fixture, verify: false); }
        catch (Exception e) { error = e; }

        handler.Method.Should().Be(HttpMethod.Put);
        handler.Path.Should().Be(fixture.GetProperty("request").GetProperty("path").GetString());
        SameJson(handler.Body, fixture.GetProperty("request").GetProperty("body"))
            .Should().BeTrue($"the typed request must send exactly the fixture body, sent {handler.Body}");

        if (status == 400)
        {
            var serverError = error.Should().BeOfType<MockServerServerException>().Which;
            serverError.Status.Should().Be(400);
            serverError.Message.Should().Be(VerdictText(json));
            return;
        }
        error.Should().BeNull();
        switch (result)
        {
            case AgentRunVerdict verdict:
                verdict.StatusCode.Should().Be(status);
                verdict.Passed.Should().Be(status == 202);
                verdict.Result.Should().Be(json.GetProperty("result").GetString());
                verdict.Summary.Should().Be(json.GetProperty("summary").GetString());
                verdict.Text.Should().Be(json.GetProperty("text").GetString());
                verdict.Observed!.ModelCalls.Should().Be(json.GetProperty("observed").GetProperty("modelCalls").GetInt32());
                var problems = json.GetProperty("problems");
                verdict.Problems.Should().HaveCount(problems.GetArrayLength());
                if (problems.GetArrayLength() > 0)
                    verdict.Problems[0].Kind.Should().Be(problems[0].GetProperty("kind").GetString());
                SameJson(verdict.Raw.GetRawText(), json).Should().BeTrue();
                break;
            case AgentCheckResult check:
                check.StatusCode.Should().Be(status);
                check.Passed.Should().Be(status == 202);
                check.Result.Should().Be(json.GetProperty("result").GetString());
                check.Summary.Should().Be(json.GetProperty("summary").GetString());
                check.Text.Should().Be(json.GetProperty("text").GetString());
                var checkProblems = json.GetProperty("problems");
                check.Problems.Should().HaveCount(checkProblems.GetArrayLength());
                if (checkProblems.GetArrayLength() > 0)
                    check.Problems[0].Kind.Should().Be(checkProblems[0].GetProperty("kind").GetString());
                SameJson(check.Body.GetRawText(), json).Should().BeTrue();
                break;
            case JsonElement explained:
                status.Should().Be(200);
                SameJson(explained.GetRawText(), json).Should().BeTrue();
                break;
            default:
                throw new InvalidOperationException($"unexpected result {result}");
        }
    }

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void VerifyForm_PassesOn202_AndFailsOn406InTheServersWords(string name)
    {
        var fixture = Load(name);
        if (fixture.GetProperty("request").GetProperty("path").GetString() == "/mockserver/llm/explainAgentRun")
            return;
        var (client, _) = Answering(fixture);
        var status = fixture.GetProperty("response").GetProperty("status").GetInt32();
        var json = fixture.GetProperty("response").GetProperty("json");
        var call = () => Call(client, fixture, verify: true);

        switch (status)
        {
            case 202:
                call.Should().NotThrow();
                break;
            case 406:
                var failure = call.Should().Throw<VerificationException>().Which;
                failure.Should().NotBeOfType<MockServerServerException>();
                failure.Message.Should().Be(VerdictText(json));
                SameJson(failure.Body, json).Should().BeTrue($"the error keeps the body as sent, got {failure.Body}");
                if (name.EndsWith("-inconclusive", StringComparison.Ordinal))
                    failure.Message.Should().StartWith("INCONCLUSIVE: ");
                break;
            case 400:
                var serverError = call.Should().Throw<MockServerServerException>().Which;
                serverError.Status.Should().Be(400);
                serverError.Message.Should().Be(VerdictText(json));
                break;
        }
    }

    [Fact]
    public void AFailedToolCall_ReadsAsTheServersMessage()
    {
        var (client, _) = Answering(Load("verifyToolCall-fail"));
        var act = () => client.VerifyToolCall(new ToolCallCheck { Provider = "OPENAI", ToolName = "cancel" });
        act.Should().Throw<VerificationException>()
            .Which.Message.Should().StartWith("FAIL: cancel was not called\n- cancel was not called");
    }

    [Fact]
    public void AnInconclusiveCostBudget_FailsTheVerifyForm_AndIsNotAPass()
    {
        var check = new CostBudgetCheck { Provider = "OPENAI", MaxCostUsd = 0.05, Run = AgentRun.Header("x-eval-run", "local-1") };
        var (client, _) = Answering(Load("verifyCostBudget-inconclusive"));
        var failure = FluentActions.Invoking(() => client.VerifyCostBudget(check)).Should().Throw<VerificationException>().Which;
        failure.Message.Should().StartWith("INCONCLUSIVE:");
        failure.Body.Should().Contain("INCOMPLETE_EVIDENCE");

        var result = client.CheckCostBudget(check);
        result.Result.Should().Be("INCONCLUSIVE");
        result.Passed.Should().BeFalse();
        result.Problems[0].Kind.Should().Be("INCOMPLETE_EVIDENCE");
    }

    [Fact]
    public void AFailedCheckWithoutText_ReadsAsTheWholeBody()
    {
        const string body = "{\"result\":\"FAIL\",\"passed\":false,\"message\":\"an older message\"}";
        var client = new MockServerClient("http://localhost:1080", new HttpClient(new StubHandler(406, body)));
        var failure = FluentActions.Invoking(() => client.VerifyToolCall(new ToolCallCheck { ToolName = "cancel" }))
            .Should().Throw<VerificationException>().Which;
        failure.Message.Should().Be(body);
        failure.Body.Should().Be(body);
    }

    [Fact]
    public void ANewerServersVerdict_DecodesAndIsNotAPass()
    {
        var (client, _) = Answering(Load("verifyAgentRun-newer-server"));
        var verdict = client.CheckAgentRun(new AgentRunCheck { Run = AgentRun.Header("x-eval-run", "paris-4") });
        verdict.Result.Should().Be("PARTIAL");
        verdict.Text.Should().StartWith("PARTIAL: ");
        verdict.Passed.Should().BeFalse();
        verdict.Problems[1].Kind.Should().Be("LOOPED_TOOL");
        verdict.Raw.GetProperty("confidence").GetDouble().Should().Be(0.4);
        verdict.Raw.GetProperty("problems")[0].GetProperty("severity").GetString().Should().Be("HIGH");
    }

    [Fact]
    public async Task TheTypedCheck_SendsThePassFixtureBody()
    {
        var fixture = Load("verifyAgentRun-pass");
        var (client, handler) = Answering(fixture);
        var verdict = await client.VerifyAgentRunAsync(new AgentRunCheck
        {
            Provider = "AUTO",
            Run = AgentRun.Header("x-eval-run", "paris-3"),
            Order = "IN_ORDER",
            ExpectedTools = new List<ExpectedTool>
            {
                new() { Name = "search", Arguments = new { city = "Paris" } },
                new() { Name = "book", MaxCalls = 1 }
            },
            MaxToolCalls = 4,
            MaxCostUsd = 0.05
        });
        verdict.Passed.Should().BeTrue();
        verdict.Result.Should().Be("PASS");
        verdict.Observed!.CostUsd.Should().Be(0.00975);
        SameJson(handler.Body, fixture.GetProperty("request").GetProperty("body")).Should().BeTrue(handler.Body);
    }

    [Fact]
    public void ZeroLimitsAreSent_AndAnEmptyCheckSendsNoDefaults()
    {
        var handler = new StubHandler(202, "{}");
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));
        client.CheckAgentRun(new AgentRunCheck
        {
            MaxToolCalls = 0,
            MaxCostUsd = 0,
            ExpectedTools = new List<ExpectedTool> { new() { Name = "x", MinCalls = 0 } }
        });
        JsonNode.DeepEquals(JsonNode.Parse(handler.Body!),
                JsonNode.Parse("{\"expectedTools\":[{\"name\":\"x\",\"minCalls\":0}],\"maxToolCalls\":0,\"maxCostUsd\":0}"))
            .Should().BeTrue(handler.Body);
        client.CheckCostBudget(new CostBudgetCheck());
        handler.Body.Should().Be("{}");
    }

    /// <summary>JSON equality that compares numbers by value, so 0 equals 0.0.</summary>
    private static bool SameByValue(JsonNode? a, JsonNode? b) => (a, b) switch
    {
        (null, null) => true,
        (JsonObject x, JsonObject y) => x.Count == y.Count && x.All(p => y.ContainsKey(p.Key) && SameByValue(p.Value, y[p.Key])),
        (JsonArray x, JsonArray y) => x.Count == y.Count && x.Zip(y).All(p => SameByValue(p.First, p.Second)),
        (JsonValue x, JsonValue y) when x.GetValueKind() == JsonValueKind.Number && y.GetValueKind() == JsonValueKind.Number
            => x.GetValue<decimal>() == y.GetValue<decimal>(),
        _ => JsonNode.DeepEquals(a, b)
    };

    /// <summary>Each case of requests/empty-and-zero-values.json, built the way a caller would.</summary>
    private static readonly Dictionary<string, Func<MockServerClient, object>> EmptyAndZeroCases = new()
    {
        ["verifyAgentRun-empty-values"] = c => c.CheckAgentRun(new AgentRunCheck
        {
            Provider = "",
            Run = new AgentRun { Source = "", Name = "", Value = "" },
            Order = "STRICT",
            ExpectedTools = new List<ExpectedTool>(),
            MaxToolCalls = 0,
            MaxCostUsd = 0,
            Path = "",
            Model = ""
        }),
        ["verifyAgentRun-zero-tool"] = c => c.CheckAgentRun(new AgentRunCheck
        {
            Order = "",
            ExpectedTools = new List<ExpectedTool> { new() { Name = "", Arguments = new { }, MinCalls = 0, MaxCalls = 0 } },
            MaxCostUsd = 0.0
        }),
        ["verifyAgentRun-unset"] = c => c.CheckAgentRun(new AgentRunCheck()),
        ["verifyToolCall-empty-values"] = c => c.CheckToolCall(new ToolCallCheck
        {
            Provider = "",
            ToolName = "",
            ArgumentsRegex = "",
            AtLeast = 0,
            AtMost = 0,
            Path = "",
            Run = new AgentRun { Source = "", Name = "", Value = "" }
        }),
        ["verifyCostBudget-empty-values"] = c => c.CheckCostBudget(new CostBudgetCheck
        {
            Provider = "",
            MaxCostUsd = 0,
            Model = "",
            Path = "",
            Run = new AgentRun { Source = "", Name = "", Value = "" }
        }),
        ["verifyCostBudget-unset"] = c => c.CheckCostBudget(new CostBudgetCheck()),
        ["verifyStructuredOutput-empty-values"] = c => c.CheckStructuredOutput(new StructuredOutputCheck
        {
            Provider = "",
            Schema = new Dictionary<string, object>(),
            Path = "",
            Run = new AgentRun { Source = "", Name = "", Value = "" }
        }),
        ["explainAgentRun-empty-values"] = c => c.ExplainAgentRun(new AgentRunExplainRequest
        {
            Provider = "",
            Path = "",
            Run = new AgentRun { Source = "", Name = "", Value = "" }
        }),
        ["explainAgentRun-unset"] = c => c.ExplainAgentRun(new AgentRunExplainRequest())
    };

    [Fact]
    public void EmptyAndZeroValues_AreSentAsWritten()
    {
        var cases = JsonNode.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "agent-run-fixtures", "requests", "empty-and-zero-values.json")))!["cases"]!.AsArray();
        cases.Select(c => (string)c!["name"]!).Should().BeEquivalentTo(EmptyAndZeroCases.Keys);
        foreach (var testCase in cases)
        {
            var name = (string)testCase!["name"]!;
            var check = (string)testCase["check"]!;
            var handler = new StubHandler(check == "explainAgentRun" ? 200 : 202, "{}");
            EmptyAndZeroCases[name](new MockServerClient("http://localhost:1080", new HttpClient(handler)));
            handler.Path.Should().Be("/mockserver/llm/" + check, name);
            SameByValue(JsonNode.Parse(handler.Body!), testCase["body"]).Should().BeTrue($"{name}: sent {handler.Body}");
        }
    }

    [Fact]
    public void ArgumentsAndSchema_KeepTheirKeysAsWritten()
    {
        var handler = new StubHandler(202, "{}");
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));
        client.CheckAgentRun(new AgentRunCheck
        {
            ExpectedTools = new List<ExpectedTool> { new() { Name = "search", Arguments = new { City = "Paris", Filters = new { MaxPrice = 200 } } } }
        });
        JsonNode.DeepEquals(JsonNode.Parse(handler.Body!),
                JsonNode.Parse("{\"expectedTools\":[{\"name\":\"search\",\"arguments\":{\"City\":\"Paris\",\"Filters\":{\"MaxPrice\":200}}}]}"))
            .Should().BeTrue(handler.Body);

        client.CheckStructuredOutput(new StructuredOutputCheck
        {
            Schema = new
            {
                type = "object",
                properties = new { HotelName = new { type = "string" } },
                required = new[] { "HotelName" }
            }
        });
        JsonNode.DeepEquals(JsonNode.Parse(handler.Body!),
                JsonNode.Parse("{\"schema\":{\"type\":\"object\",\"properties\":{\"HotelName\":{\"type\":\"string\"}},\"required\":[\"HotelName\"]}}"))
            .Should().BeTrue(handler.Body);

        var dictionary = new Dictionary<string, object> { ["HotelName"] = "x" };
        var element = JsonDocument.Parse("{\"HotelName\":\"x\"}").RootElement;
        foreach (var arguments in new object[] { dictionary, element })
        {
            client.CheckAgentRun(new AgentRunCheck { ExpectedTools = new List<ExpectedTool> { new() { Name = "book", Arguments = arguments } } });
            JsonNode.Parse(handler.Body!)!["expectedTools"]![0]!["arguments"]!["HotelName"]!.GetValue<string>().Should().Be("x", handler.Body);
        }
    }

    [Theory]
    [InlineData(202, "verifyAgentRun")]
    [InlineData(406, "verifyAgentRun")]
    [InlineData(202, "verifyToolCall")]
    [InlineData(406, "verifyCostBudget")]
    [InlineData(200, "explainAgentRun")]
    public void AnAnswerThatIsNotJson_IsAServerError(int status, string check)
    {
        const string body = "<html>proxy error</html>";
        var client = new MockServerClient("http://localhost:1080", new HttpClient(new StubHandler(status, body)));
        Action call = check switch
        {
            "verifyAgentRun" => () => client.CheckAgentRun(new AgentRunCheck()),
            "verifyToolCall" => () => client.CheckToolCall(new ToolCallCheck()),
            "verifyCostBudget" => () => client.CheckCostBudget(new CostBudgetCheck()),
            _ => () => client.ExplainAgentRun(new AgentRunExplainRequest())
        };
        var error = FluentActions.Invoking(call).Should().Throw<MockServerServerException>().Which;
        error.Status.Should().Be(status);
        error.Body.Should().Be(body);
    }

    [Fact]
    public void AVerdictOfTheWrongShape_IsAServerError()
    {
        var client = new MockServerClient("http://localhost:1080", new HttpClient(new StubHandler(202, "[1,2]")));
        FluentActions.Invoking(() => client.CheckAgentRun(new AgentRunCheck()))
            .Should().Throw<MockServerServerException>().Which.Status.Should().Be(202);
    }

    [Fact]
    public void OtherStatuses_AreServerErrors_AndAnEmpty406FailsClosed()
    {
        MockServerClient Client(int status, string body)
            => new("http://localhost:1080", new HttpClient(new StubHandler(status, body)));

        FluentActions.Invoking(() => Client(406, "").VerifyAgentRun(new AgentRunCheck()))
            .Should().Throw<VerificationException>().Which.Message.Should().Be("HTTP 406");
        FluentActions.Invoking(() => Client(200, "{\"result\":\"PASS\"}").CheckAgentRun(new AgentRunCheck()))
            .Should().Throw<MockServerServerException>().Which.Status.Should().Be(200);
        var unavailable = FluentActions.Invoking(() => Client(503, "{\"error\":\"stopping\"}").VerifyStructuredOutput(new StructuredOutputCheck()))
            .Should().Throw<MockServerServerException>().Which;
        unavailable.Status.Should().Be(503);
        unavailable.Message.Should().Be("stopping");
        FluentActions.Invoking(() => Client(429, "{\"error\":\"busy\"}").ExplainAgentRun(new AgentRunExplainRequest()))
            .Should().Throw<MockServerServerException>().Which.Status.Should().Be(429);
    }
}
