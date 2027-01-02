using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Text.Json;
using FluentAssertions;
using MockServer.Client.Exceptions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// Every case in test-fixtures/errors, answered as a 10.x server answers it (JSON, because the client asks for it)
/// and as an older server does (text), reaches the caller as the same error with the server's own words.
/// </summary>
public class ServerErrorFixtureTests
{
    private sealed class StubHandler : HttpMessageHandler
    {
        private readonly int _status;
        private readonly string _body;
        private readonly string _contentType;

        public StubHandler(int status, string body, string contentType)
        {
            _status = status;
            _body = body;
            _contentType = contentType;
        }

        public string? Accept { get; private set; }

        protected override Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Accept = request.Headers.Accept.ToString();
            var content = new StringContent(_body, Encoding.UTF8);
            content.Headers.ContentType = System.Net.Http.Headers.MediaTypeHeaderValue.Parse(_contentType);
            return Task.FromResult(new HttpResponseMessage((HttpStatusCode)_status) { Content = content });
        }
    }

    public static IEnumerable<object[]> Fixtures()
        => Directory.GetFiles(Path.Combine(AppContext.BaseDirectory, "error-fixtures"), "*.json")
            .OrderBy(path => path, StringComparer.Ordinal)
            .Select(path => new object[] { Path.GetFileName(path) });

    private static JsonElement Load(string name)
        => JsonDocument.Parse(File.ReadAllText(Path.Combine(AppContext.BaseDirectory, "error-fixtures", name))).RootElement;

    /// <summary>The documented operation a fixture exercises: its <c>operation</c>, else its method and path without the query.</summary>
    private static string Operation(JsonElement fixture)
    {
        if (fixture.TryGetProperty("operation", out var operation) && operation.ValueKind == JsonValueKind.String)
            return operation.GetString()!;
        var request = fixture.GetProperty("request");
        return request.GetProperty("method").GetString() + " " + request.GetProperty("path").GetString()!.Split('?')[0];
    }

    private static bool IsVerification(string operation)
        => operation is "PUT /mockserver/verify" or "PUT /mockserver/verifySequence";

    /// <summary>The client call for an operation. Operations without their own call go through Reset, which
    /// throws <see cref="MockServerServerException"/> for every status from 400 up.</summary>
    private static Exception Call(MockServerClient client, string operation)
    {
        Action call = operation switch
        {
            "PUT /mockserver/expectation" => () => client.Upsert(new Expectation
            {
                HttpRequest = HttpRequest.Request().WithPath("/orders").Build()
            }),
            "PUT /mockserver/verify" => () => client.Verify(
                HttpRequest.Request().WithMethod("GET").WithPath("/orders"), VerificationTimes.AtLeastTimes(1)),
            "PUT /mockserver/verifySequence" => () => client.VerifySequence(
                HttpRequest.Request().WithPath("/login"), HttpRequest.Request().WithPath("/orders")),
            _ => () => client.Reset()
        };
        return FluentActions.Invoking(call).Should().Throw<Exception>().Which;
    }

    private static string? Text(JsonElement element, string name)
        => element.TryGetProperty(name, out var value) && value.ValueKind == JsonValueKind.String ? value.GetString() : null;

    private static string? ProblemField(MockServerProblem problem, string key) => key switch
    {
        "kind" => problem.Kind,
        "schemaType" => problem.SchemaType,
        "keyword" => problem.Keyword,
        "location" => problem.Location,
        "pointer" => problem.Pointer,
        "message" => problem.Message,
        "hint" => problem.Hint,
        "expected" => problem.Expected,
        "found" => problem.Found,
        _ => throw new Xunit.Sdk.XunitException($"the client keeps no problem field {key}")
    };

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void EachJsonError_CarriesTheServerTextAndFields(string name)
    {
        var fixture = Load(name);
        var operation = Operation(fixture);
        var expected = fixture.GetProperty("response");
        var status = expected.GetProperty("status").GetInt32();
        var json = expected.GetProperty("json");
        var text = json.GetProperty("text").GetString()!;
        var body = json.GetRawText();
        var handler = new StubHandler(status, body, "application/json; charset=utf-8");
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));

        var error = Call(client, operation);

        handler.Accept.Should().Be("application/json");
        error.Message.Should().Be(text);
        if (status == 406 && IsVerification(operation))
        {
            error.Should().BeOfType<VerificationException>();
            return;
        }
        var server = error.Should().BeOfType<MockServerServerException>().Which;
        server.Status.Should().Be(status);
        server.Kind.Should().Be(Text(json, "kind"));
        server.Fix.Should().Be(Text(json, "fix"));
        server.Body.Should().Be(body);
        JsonElement.DeepEquals(JsonDocument.Parse(server.Body).RootElement, json).Should().BeTrue();
        var problems = json.TryGetProperty("problems", out var items) ? items.EnumerateArray().ToList() : new List<JsonElement>();
        server.Problems.Should().HaveCount(problems.Count);
        for (var i = 0; i < problems.Count; i++)
        {
            foreach (var field in problems[i].EnumerateObject())
                ProblemField(server.Problems[i], field.Name).Should().Be(field.Value.GetString(), $"problem {i} {field.Name}");
        }
    }

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void EachTextErrorFromAnOlderServer_IsUsedAsSent(string name)
    {
        var fixture = Load(name);
        var operation = Operation(fixture);
        var expected = fixture.GetProperty("response");
        var status = expected.GetProperty("status").GetInt32();
        var text = expected.GetProperty("text").GetString()!;
        var contentType = expected.GetProperty("contentTypeWithoutAccept").GetString()!;
        var client = new MockServerClient("http://localhost:1080",
            new HttpClient(new StubHandler(status, text, contentType)));

        var error = Call(client, operation);

        error.Message.Should().Be(text);
        if (status == 406 && IsVerification(operation))
        {
            error.Should().BeOfType<VerificationException>();
            return;
        }
        var server = error.Should().BeOfType<MockServerServerException>().Which;
        server.Status.Should().Be(status);
        server.Kind.Should().BeNull();
        server.Problems.Should().BeEmpty();
        server.Fix.Should().BeNull();
        server.Body.Should().Be(text);
    }

    [Fact]
    public void AnOlderServersJsonErrorField_IsTheMessage()
    {
        var client = new MockServerClient("http://localhost:1080",
            new HttpClient(new StubHandler(403, "{\"error\":\"load generation not enabled\"}", "application/json")));

        var act = () => client.StartLoadScenarios("smoke");

        var server = act.Should().Throw<MockServerServerException>().Which;
        server.Message.Should().Be("load generation not enabled");
        server.Status.Should().Be(403);
        server.Kind.Should().BeNull();
    }

    [Fact]
    public void AnErrorWithNoBody_NamesTheStatus()
    {
        var client = new MockServerClient("http://localhost:1080",
            new HttpClient(new StubHandler(404, "", "text/plain")));

        var act = () => client.Verify(HttpRequest.Request().WithPath("/orders"), VerificationTimes.AtLeastTimes(1));

        var server = act.Should().Throw<MockServerServerException>().Which;
        server.Message.Should().Be("HTTP 404");
        server.Status.Should().Be(404);
    }

    [Fact]
    public void ACallerSetAcceptHeader_IsKept()
    {
        var handler = new StubHandler(200, "", "application/json");
        var http = new HttpClient(handler);
        http.DefaultRequestHeaders.Accept.ParseAdd("application/vnd.example+json");
        var client = new MockServerClient("http://localhost:1080", http);

        client.Reset();

        handler.Accept.Should().Be("application/vnd.example+json");
    }

    [Fact]
    public void AConnectionFailure_IsATransportError_NotAServerError()
    {
        var listener = new TcpListener(IPAddress.Loopback, 0);
        listener.Start();
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        listener.Stop();
        var client = new MockServerClient("127.0.0.1", port);

        var act = () => client.Verify(HttpRequest.Request().WithPath("/orders"), VerificationTimes.AtLeastTimes(1));

        act.Should().Throw<HttpRequestException>();
    }

    [Fact]
    public void AVerifyAnsweredWith200_IsAServerError_NotAFailedVerification()
    {
        var client = new MockServerClient("http://localhost:1080",
            new HttpClient(new StubHandler(200, "", "text/plain")));

        var act = () => client.Verify(HttpRequest.Request().WithPath("/orders"), VerificationTimes.AtLeastTimes(1));

        var error = act.Should().Throw<MockServerClientException>().Which;
        error.Should().BeOfType<MockServerServerException>();
        error.Should().NotBeOfType<VerificationException>();
        ((MockServerServerException)error).Status.Should().Be(200);
        error.Message.Should().Be("HTTP 200");
    }

    [Fact]
    public void AVerifySequenceAnsweredWith200_IsAServerError()
    {
        var client = new MockServerClient("http://localhost:1080",
            new HttpClient(new StubHandler(200, "", "text/plain")));

        var act = () => client.VerifySequence(HttpRequest.Request().WithPath("/orders"));

        act.Should().Throw<MockServerServerException>().Where(e => e.Status == 200).WithMessage("HTTP 200");
    }

    [Fact]
    public void AnErrorBodyLongerThanTheCap_IsCutAndMarked()
    {
        var max = MockServerServerException.MaxErrorBody;
        var cut = new string('x', max) + "\n[truncated by the client]";

        var error = MockServerServerException.FromResponse(500, new string('x', max + 10));
        var exact = MockServerServerException.FromResponse(500, new string('x', max));

        error.Message.Should().Be(cut);
        error.Body.Should().Be(cut);
        exact.Message.Should().Be(new string('x', max));
        exact.Body.Should().Be(new string('x', max));
    }
}
