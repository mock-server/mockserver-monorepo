using System.Net.Http;
using System.Text;
using System.Text.Json;
using FluentAssertions;
using MockServer.Client.Exceptions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.IntegrationTests;

/// <summary>
/// The per-run agent checks against a running MockServer (MOCKSERVER_URL). Each test records its own
/// run under a unique value and never resets the server.
/// </summary>
[Collection("Integration")]
public class AgentRunIntegrationTests : IDisposable
{
    private readonly string? _url = Environment.GetEnvironmentVariable("MOCKSERVER_URL");
    private readonly MockServerClient? _client;

    public AgentRunIntegrationTests()
    {
        if (string.IsNullOrEmpty(_url)) return;
        var uri = new Uri(_url);
        _client = new MockServerClient(uri.Host, uri.Port, secure: uri.Scheme == "https");
    }

    public void Dispose() => _client?.Dispose();

    private void SkipIfNoServer()
    {
        if (_client == null && Environment.GetEnvironmentVariable("MOCKSERVER_REQUIRE_SERVER") == "true")
            throw new InvalidOperationException("MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_URL is not set — refusing to skip.");
        Skip.If(_client == null, "MOCKSERVER_URL environment variable not set; skipping integration test.");
    }

    private static async Task<int> SendJsonAsync(HttpClient http, HttpMethod method, string url, object body, string? run = null)
    {
        var request = new HttpRequestMessage(method, url)
        {
            Content = new StringContent(JsonSerializer.Serialize(body), Encoding.UTF8, "application/json")
        };
        if (run != null) request.Headers.Add("x-eval-run", run);
        using var response = await http.SendAsync(request);
        return (int)response.StatusCode;
    }

    /// <summary>Scripts an OpenAI agent that calls search, then answers, every request carrying x-eval-run.</summary>
    private async Task RecordRunAsync(string run)
    {
        var baseUrl = _url!.TrimEnd('/');
        using var http = new HttpClient();
        var question = new Dictionary<string, object?> { ["role"] = "user", ["content"] = "Book a hotel in Paris" };
        var toolCall = new Dictionary<string, object?>
        {
            ["role"] = "assistant",
            ["content"] = null,
            ["tool_calls"] = new object[]
            {
                new { id = "call_1", type = "function", function = new { name = "search", arguments = "{\"city\":\"Paris\"}" } }
            }
        };
        var answer = new Dictionary<string, object?> { ["role"] = "assistant", ["content"] = "{\"hotel\":\"Ritz\"}" };
        var replies = new[] { toolCall, answer };
        var expectations = replies.Select((reply, turn) => new Dictionary<string, object?>
        {
            ["priority"] = 100 - turn,
            ["times"] = new { remainingTimes = 1 },
            ["httpRequest"] = new Dictionary<string, object?>
            {
                ["method"] = "POST",
                ["path"] = "/v1/chat/completions",
                ["headers"] = new Dictionary<string, string[]> { ["x-eval-run"] = new[] { run } }
            },
            ["httpResponse"] = new Dictionary<string, object?>
            {
                ["headers"] = new Dictionary<string, string[]> { ["content-type"] = new[] { "application/json" } },
                ["body"] = JsonSerializer.Serialize(new Dictionary<string, object?>
                {
                    ["id"] = $"chatcmpl-{turn + 1}",
                    ["object"] = "chat.completion",
                    ["created"] = turn + 1,
                    ["model"] = "gpt-4o",
                    ["choices"] = new object[]
                    {
                        new Dictionary<string, object?> { ["index"] = 0, ["message"] = reply, ["finish_reason"] = turn == 0 ? "tool_calls" : "stop" }
                    },
                    ["usage"] = new { prompt_tokens = 1000 + 100 * turn, completion_tokens = 50, total_tokens = 1050 + 100 * turn }
                })
            }
        }).ToArray();
        (await SendJsonAsync(http, HttpMethod.Put, baseUrl + "/mockserver/expectation", expectations)).Should().Be(201);

        var toolResult = new Dictionary<string, object?> { ["role"] = "tool", ["tool_call_id"] = "call_1", ["content"] = "Ritz, 300 EUR" };
        foreach (var history in new[] { new object[] { question }, new object[] { question, toolCall, toolResult } })
        {
            var status = await SendJsonAsync(http, HttpMethod.Post, baseUrl + "/v1/chat/completions",
                new { model = "gpt-4o", messages = history }, run);
            status.Should().Be(200);
        }
    }

    [SkippableFact]
    public async Task AgentRunChecks_AnswerForARecordedRun()
    {
        SkipIfNoServer();
        var value = "dotnet-" + Guid.NewGuid().ToString("N");
        await RecordRunAsync(value);
        var run = AgentRun.Header("x-eval-run", value);

        var verdict = await _client!.VerifyAgentRunAsync(new AgentRunCheck
        {
            Run = run,
            ExpectedTools = new List<ExpectedTool> { new() { Name = "search" } }
        });
        verdict.Passed.Should().BeTrue();
        verdict.Result.Should().Be("PASS");

        var book = new AgentRunCheck { Run = run, ExpectedTools = new List<ExpectedTool> { new() { Name = "book" } } };
        var missing = _client.CheckAgentRun(book);
        missing.Passed.Should().BeFalse();
        missing.Problems[0].Kind.Should().Be("MISSING_CALL");
        var failure = FluentActions.Invoking(() => _client.VerifyAgentRun(book)).Should().Throw<VerificationException>().Which;
        failure.Message.Should().StartWith("FAIL: ");
        failure.Body.Should().Contain("MISSING_CALL");

        var noTools = _client.CheckAgentRun(new AgentRunCheck { Run = run, Order = "STRICT", ExpectedTools = new List<ExpectedTool>() });
        noTools.Passed.Should().BeFalse("STRICT with no expected tools must fail a run that called search");
        noTools.Result.Should().Be("FAIL");

        var toolCall = _client.CheckToolCall(new ToolCallCheck { Provider = "OPENAI", ToolName = "search", Run = run });
        toolCall.Passed.Should().BeTrue();
        toolCall.Result.Should().Be("PASS");
        toolCall.Text.Should().StartWith("PASS: ");
        var cost = _client.CheckCostBudget(new CostBudgetCheck { Provider = "OPENAI", MaxCostUsd = 0.05, Run = run });
        cost.Passed.Should().BeTrue();
        cost.Body.GetProperty("withinBudget").GetBoolean().Should().BeTrue();
        var output = _client.CheckStructuredOutput(new StructuredOutputCheck
        {
            Provider = "OPENAI",
            Schema = new { type = "object", required = new[] { "hotel" } },
            Run = run
        });
        output.Body.ValueKind.Should().Be(JsonValueKind.Object);
        var explained = _client.ExplainAgentRun(new AgentRunExplainRequest { Provider = "OPENAI", Run = run });
        explained.GetProperty("toolCallSequence").ValueKind.Should().Be(JsonValueKind.Array);
    }
}
