using System.Text.Json;
using System.Text.Json.Nodes;
using FluentAssertions;
using MockServer.Client.Exceptions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.IntegrationTests;

/// <summary>
/// Live: a field the model does not know, read from JSON into <see cref="Expectation"/>, reaches MockServer,
/// which refuses it and names it. Reads every file in repo-root <c>test-fixtures/unknown-fields/</c>.
/// </summary>
[Collection("Integration")]
public class UnknownFieldsIntegrationTests : IDisposable
{
    private readonly MockServerClient? _client;

    public UnknownFieldsIntegrationTests()
    {
        var url = Environment.GetEnvironmentVariable("MOCKSERVER_URL");
        if (string.IsNullOrEmpty(url))
        {
            return;
        }
        var uri = new Uri(url);
        _client = new MockServerClient(uri.Host, uri.Port, secure: uri.Scheme == "https");
    }

    public void Dispose() => _client?.Dispose();

    private void SkipIfNoServer()
    {
        if (_client == null && Environment.GetEnvironmentVariable("MOCKSERVER_REQUIRE_SERVER") == "true")
        {
            throw new InvalidOperationException("MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_URL is not set — refusing to skip.");
        }
        Skip.If(_client == null, "MOCKSERVER_URL environment variable not set; skipping integration test.");
    }

    // A matcher object in headers, query parameters or cookies needs the client's converter to be read.
    private static readonly JsonSerializerOptions ConverterOptions = new() { Converters = { new HttpRequestConverter() } };

    private static string FixturesDir => Path.Combine(AppContext.BaseDirectory, "unknown-fields");

    public static IEnumerable<object[]> Fixtures() =>
        Directory.EnumerateFiles(FixturesDir, "*.json")
            .Where(p => Path.GetFileName(p) != "expected-problems.json")
            .OrderBy(p => p, StringComparer.Ordinal)
            .Select(p => new object[] { Path.GetFileName(p) });

    private MockServerServerException UpsertFixture(string fixture)
    {
        var expectation = JsonSerializer.Deserialize<Expectation>(File.ReadAllText(Path.Combine(FixturesDir, fixture)))!;
        var refused = () => _client!.Upsert(expectation);
        return refused.Should().Throw<MockServerServerException>().Which;
    }

    [SkippableTheory]
    [MemberData(nameof(Fixtures))]
    public void EveryFixture_IsRefused_AtEachUnknownField(string fixture)
    {
        SkipIfNoServer();
        var expected = JsonNode.Parse(File.ReadAllText(Path.Combine(FixturesDir, "expected-problems.json")))![fixture]!
            .AsArray().Select(p => p!.GetValue<string>()).ToList();

        var e = UpsertFixture(fixture);

        e.Status.Should().Be(400);
        e.Kind.Should().Be("INVALID_EXPECTATION");
        // Upsert sends a JSON array, so each pointer starts with the expectation's index.
        e.Problems.Select(p => p.Pointer).Should().BeEquivalentTo(expected.Select(p => "/0" + p));
    }

    [SkippableFact]
    public void TopLevelTypo_IsRefused_WithAHintForHttpRequest()
    {
        SkipIfNoServer();

        var e = UpsertFixture("top_level_typo.json");

        e.Status.Should().Be(400);
        e.Kind.Should().Be("INVALID_EXPECTATION");
        e.Problems.Should().ContainSingle(p => p.Pointer == "/0/httpRequst")
            .Which.Hint.Should().Contain("\"httpRequest\"");
    }

    [SkippableFact]
    public void RetrievedExpectation_SentBack_StillUpserts()
    {
        SkipIfNoServer();
        _client!.Reset();
        _client.Upsert(new Expectation
        {
            Id = "unknown-fields-roundtrip",
            HttpRequest = HttpRequest.Request().WithPath("/unknown-fields/roundtrip").Build(),
            HttpResponse = HttpResponse.Response().WithStatusCode(200).WithBody("ok").Build(),
        });

        var retrieved = _client.RetrieveActiveExpectations(HttpRequest.Request().WithPath("/unknown-fields/roundtrip").Build());
        retrieved.Should().ContainSingle();

        var upserted = _client.Upsert(retrieved.ToArray());

        upserted.Should().ContainSingle().Which.Id.Should().Be("unknown-fields-roundtrip");
        _client.RetrieveActiveExpectations().Should().ContainSingle(e => e.Id == "unknown-fields-roundtrip");
    }

    [SkippableFact]
    public void TypoInsideAMatcherObject_IsRefused_AtItsPointer()
    {
        SkipIfNoServer();
        var expectation = JsonSerializer.Deserialize<Expectation>(
            "{\"httpRequest\":{\"path\":\"/unknown-fields/matcher-typo\",\"headers\":{\"X\":[{\"vaule\":\"a\"}]},\"cookies\":{\"c\":{\"vaule\":\"b\"}}}," +
            "\"httpResponse\":{\"statusCode\":200}}", ConverterOptions)!;

        var refused = () => _client!.Upsert(expectation);

        var e = refused.Should().Throw<MockServerServerException>().Which;
        e.Status.Should().Be(400);
        e.Kind.Should().Be("INVALID_EXPECTATION");
        e.Problems.Select(p => p.Pointer).Should().BeEquivalentTo(
            "/0/httpRequest/headers/X/0/vaule", "/0/httpRequest/cookies/c/vaule");
        e.Problems.Should().OnlyContain(p => p.Hint != null && p.Hint.Contains("\"value\""));
    }

    [SkippableFact]
    public void SchemaHeaderMatcher_LoadedRetrievedAndSentBack_StillRefusesOtherValues()
    {
        SkipIfNoServer();
        _client!.Reset();
        const string path = "/unknown-fields/schema-header";
        var loaded = JsonSerializer.Deserialize<Expectation>(
            "{\"id\":\"schema-header\",\"httpRequest\":{\"path\":\"" + path + "\"," +
            "\"headers\":{\"X\":[{\"schema\":{\"type\":\"string\",\"pattern\":\"^a$\"}}]}}," +
            "\"httpResponse\":{\"statusCode\":200,\"body\":\"matched\"}}", ConverterOptions)!;
        _client.Upsert(loaded);

        var retrieved = _client.RetrieveActiveExpectations(HttpRequest.Request().WithPath(path).Build());
        retrieved.Should().ContainSingle();
        _client.Upsert(retrieved.ToArray());

        StatusFor(path, "a").Should().Be(200);
        StatusFor(path, "zzz").Should().Be(404, "the schema allows only \"a\"; a header matcher read as \"\" would match any value");
    }

    [SkippableFact]
    public void ParameterStyleQueryParameter_LoadedRetrievedAndSentBack_MatchesAsWritten()
    {
        SkipIfNoServer();
        _client!.Reset();
        const string path = "/unknown-fields/parameter-style";
        var loaded = JsonSerializer.Deserialize<Expectation>(
            "{\"id\":\"parameter-style\",\"httpRequest\":{\"path\":\"" + path + "\"," +
            "\"queryStringParameters\":{\"q\":{\"parameterStyle\":\"FORM_EXPLODED\",\"values\":[\"a\",\"b\"]}}}," +
            "\"httpResponse\":{\"statusCode\":200}}", ConverterOptions)!;
        _client.Upsert(loaded);
        _client.Upsert(_client.RetrieveActiveExpectations(HttpRequest.Request().WithPath(path).Build()).ToArray());

        Status(path + "?q=a&q=b").Should().Be(200);
        Status(path + "?q=zzz").Should().Be(404);
    }

    [SkippableFact]
    public void LiteralBangPath_LoadedRetrievedAndSentBack_IsNotReadAsNegated()
    {
        SkipIfNoServer();
        _client!.Reset();
        // the literal path "!/unknown-fields/bang"; the plain string "!/unknown-fields/bang" means "any path but /unknown-fields/bang"
        var loaded = JsonSerializer.Deserialize<Expectation>(
            "{\"id\":\"literal-bang\",\"httpRequest\":{\"path\":{\"not\":false,\"value\":\"!/unknown-fields/bang\"}}," +
            "\"httpResponse\":{\"statusCode\":200}}", ConverterOptions)!;
        _client.Upsert(loaded);
        _client.Upsert(_client.RetrieveActiveExpectations().ToArray());

        Status("/unknown-fields/other").Should().Be(404);
    }

    [SkippableFact]
    public void ObjectFormClientIpJwtAndListFormHeaders_RetrievedAndSentBack_AreStoredUnchanged()
    {
        SkipIfNoServer();
        _client!.Reset();
        var loaded = JsonSerializer.Deserialize<Expectation>(
            "{\"id\":\"object-forms\",\"httpRequest\":{\"path\":\"/unknown-fields/object-forms\"," +
            "\"clientIp\":{\"not\":true,\"value\":\"10.0.0.0/8\"}," +
            "\"jwt\":{\"issuer\":{\"schema\":{\"type\":\"string\",\"pattern\":\"^a$\"}},\"claims\":{\"sub\":{\"not\":true,\"value\":\"x\"}}}," +
            "\"clientCertificate\":{\"subject\":{\"schema\":{\"type\":\"string\"}}}," +
            "\"headers\":[{\"name\":\"X\",\"values\":[\"a\"]}]},\"httpResponse\":{\"statusCode\":200}}", ConverterOptions)!;
        _client.Upsert(loaded);
        var first = StoredRequest();

        _client.Upsert(_client.RetrieveActiveExpectations().ToArray());

        JsonNode.DeepEquals(StoredRequest(), first).Should().BeTrue("a retrieved request sent back must be stored as it was");
        first!["clientIp"]!.ToJsonString().Should().Contain("10.0.0.0/8");
        first["jwt"]!["issuer"]!.ToJsonString().Should().Contain("^a$");
    }

    private static JsonNode? StoredRequest()
    {
        using var http = new HttpClient();
        var url = Environment.GetEnvironmentVariable("MOCKSERVER_URL")!.TrimEnd('/') + "/mockserver/retrieve?type=active_expectations&format=json";
        using var response = http.Send(new HttpRequestMessage(HttpMethod.Put, url));
        return JsonNode.Parse(response.Content.ReadAsStringAsync().GetAwaiter().GetResult())!.AsArray()[0]!["httpRequest"];
    }

    private static int Status(string pathAndQuery)
    {
        using var http = new HttpClient();
        using var response = http.Send(new HttpRequestMessage(HttpMethod.Get, Environment.GetEnvironmentVariable("MOCKSERVER_URL")!.TrimEnd('/') + pathAndQuery));
        return (int)response.StatusCode;
    }

    private static int StatusFor(string path, string header)
    {
        using var http = new HttpClient();
        using var request = new HttpRequestMessage(HttpMethod.Get, Environment.GetEnvironmentVariable("MOCKSERVER_URL")!.TrimEnd('/') + path);
        request.Headers.Add("X", header);
        using var response = http.Send(request);
        return (int)response.StatusCode;
    }
}

