using System.Reflection;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using System.Text.Json.Serialization.Metadata;
using FluentAssertions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// A field the model does not know, read from JSON into a model that is then sent, goes back out
/// unchanged, at every level, so MockServer can name it (and suggest the field meant) instead of the
/// client dropping it silently. Reads every file in repo-root <c>test-fixtures/unknown-fields/</c>,
/// whose README defines what this test checks.
/// </summary>
public class UnknownFieldsTests
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        Converters = { new HttpRequestConverter() }
    };

    private static string FixturesDir => Path.Combine(AppContext.BaseDirectory, "unknown-fields");

    public static IEnumerable<object[]> Fixtures() =>
        Directory.EnumerateFiles(FixturesDir, "*.json")
            .Where(p => Path.GetFileName(p) != "expected-problems.json")
            .OrderBy(p => p, StringComparer.Ordinal)
            .Select(p => new object[] { Path.GetFileName(p) });

    // ---------------------------------------------------------------------------------------------
    // Every model class on a send path carries a catch-all
    // ---------------------------------------------------------------------------------------------

    // The types a user can read from JSON (a file, a retrieved or recorded expectation, a callback
    // request) and then send.
    private static readonly Type[] SendRoots =
    {
        typeof(Expectation), typeof(OpenApiExpectation), typeof(HttpRequest), typeof(HttpResponse),
        typeof(Verification), typeof(VerificationSequence),
    };

    // Reachable types that keep unknown fields another way, or cannot.
    private static readonly Dictionary<Type, string> NotCovered = new()
    {
        [typeof(Body)] = "BodyJsonConverter keeps them in the public Body.AdditionalProperties",
    };

    internal static IReadOnlyCollection<Type> ReachableModelTypes()
    {
        // Walk the default contract (no client converters) so HttpRequest's own properties are visited.
        var walkOptions = new JsonSerializerOptions { TypeInfoResolver = new DefaultJsonTypeInfoResolver() };
        var seen = new HashSet<Type>();
        var queue = new Queue<Type>(SendRoots);
        while (queue.Count > 0)
        {
            var type = queue.Dequeue();
            type = Nullable.GetUnderlyingType(type) ?? type;
            if (!seen.Add(type))
            {
                continue;
            }
            var info = walkOptions.GetTypeInfo(type);
            var next = info.Kind switch
            {
                JsonTypeInfoKind.Object => info.Properties.Select(p => p.PropertyType),
                JsonTypeInfoKind.Enumerable => new[] { info.ElementType! },
                JsonTypeInfoKind.Dictionary => new[] { info.KeyType!, info.ElementType! },
                _ => Enumerable.Empty<Type>(),
            };
            foreach (var t in next)
            {
                queue.Enqueue(t);
            }
        }
        return seen
            .Where(t => t.Assembly == typeof(Expectation).Assembly && t.IsClass)
            .OrderBy(t => t.FullName, StringComparer.Ordinal)
            .ToList();
    }

    private static PropertyInfo? CatchAll(Type type) =>
        type.GetProperties(BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic)
            .SingleOrDefault(p => p.GetCustomAttribute<JsonExtensionDataAttribute>() is not null);

    [Fact]
    public void EveryModelClassOnASendPath_HasANonPublicCatchAll()
    {
        var missing = new List<string>();
        foreach (var type in ReachableModelTypes().Where(t => !NotCovered.ContainsKey(t)))
        {
            var catchAll = CatchAll(type);
            if (catchAll is null)
            {
                missing.Add(type.FullName!);
                continue;
            }
            catchAll.PropertyType.Should().Be(typeof(Dictionary<string, JsonElement>), type.FullName);
            (catchAll.GetMethod!.IsPublic || catchAll.SetMethod!.IsPublic).Should().BeFalse(
                "{0}'s catch-all must not be public: users cannot fill it, so a typed key is never sent twice", type.FullName);
        }
        missing.Should().BeEmpty("every model class reachable from a send path must keep unknown fields, missing:\n{0}", string.Join("\n", missing));
    }

    // ---------------------------------------------------------------------------------------------
    // The shared fixtures: read into Expectation, write back, nothing lost, added or sent twice
    // ---------------------------------------------------------------------------------------------

    private static string RoundTrip(string json, JsonSerializerOptions options) =>
        JsonSerializer.Serialize(JsonSerializer.Deserialize<Expectation>(json, options), options);

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void Fixture_RoundTripsWithEveryUnknownFieldKept(string fixture)
    {
        var json = File.ReadAllText(Path.Combine(FixturesDir, fixture));

        var output = RoundTrip(json, JsonOptions);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(output))
            .Should().BeTrue("{0} must round-trip with every field kept, got:\n{1}", fixture, output);
    }

    [Theory]
    [MemberData(nameof(Fixtures))]
    public void Fixture_RoundTripsWithDefaultSerializerOptionsToo(string fixture)
    {
        // A user reading a file with JsonSerializer's defaults, not the client's options.
        var json = File.ReadAllText(Path.Combine(FixturesDir, fixture));
        var defaults = new JsonSerializerOptions { DefaultIgnoreCondition = JsonIgnoreCondition.WhenWritingNull };

        var output = RoundTrip(json, defaults);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(output))
            .Should().BeTrue("{0} must round-trip with every field kept, got:\n{1}", fixture, output);
    }

    [Fact]
    public void UnknownKeys_KeepTheirOrder_AfterTheKnownOnes()
    {
        var output = JsonNode.Parse(RoundTrip(File.ReadAllText(Path.Combine(FixturesDir, "field_order.json")), JsonOptions))!;

        Keys(output).Should().Equal("httpRequest", "httpResponse", "zulu", "alpha", "mike");
        Keys(output["httpRequest"]!).Should().Equal("path", "yankee", "bravo", "xray");
    }

    [Fact]
    public void UnknownKeys_StayLast_WhenAMatcherMapIsWrittenAfterThem()
    {
        // A '!'-prefixed literal goes in HeaderMatchers, which the converter writes after the default fields.
        var json = "{\"path\":\"/x\",\"zulu\":1,\"headers\":{\"X\":[{\"not\":false,\"value\":\"!v\"}]},\"alpha\":2}";

        var output = JsonNode.Parse(JsonSerializer.Serialize(JsonSerializer.Deserialize<HttpRequest>(json, JsonOptions), JsonOptions))!;

        Keys(output).Should().Equal("path", "headers", "zulu", "alpha");
        output["headers"]!["X"]![0]!["value"]!.GetValue<string>().Should().Be("!v");
    }

    [Fact]
    public void UnknownNumbers_KeepTheirExactText()
    {
        var output = RoundTrip(File.ReadAllText(Path.Combine(FixturesDir, "numbers.json")), JsonOptions);

        foreach (var literal in new[]
                 {
                     "\"maxSafePlusOne\":9007199254740993", "\"u64Max\":18446744073709551615",
                     "\"i64Min\":-9223372036854775808", "\"beyondU64\":123456789012345678901234567890",
                     "\"longDecimal\":0.1000000000000000055511151231257827", "\"exponent\":1.5e300",
                 })
        {
            output.Should().Contain(literal);
        }
    }

    [Fact]
    public void TopLevelTypo_IsSent()
    {
        var output = JsonNode.Parse(RoundTrip(File.ReadAllText(Path.Combine(FixturesDir, "top_level_typo.json")), JsonOptions))!;

        output["httpRequst"]!["path"]!.GetValue<string>().Should().Be("/typo");
        output.AsObject().ContainsKey("httpRequest").Should().BeFalse();
    }

    // ---------------------------------------------------------------------------------------------
    // Nothing new for a valid model; a typed value is never sent twice
    // ---------------------------------------------------------------------------------------------

    [Fact]
    public void CatchAll_StaysNull_WhenThereAreNoUnknownFields()
    {
        var expectation = JsonSerializer.Deserialize<Expectation>(
            "{\"httpRequest\":{\"path\":\"/a\",\"body\":{\"type\":\"STRING\",\"string\":\"x\"}},\"httpResponse\":{\"statusCode\":200},\"times\":{\"remainingTimes\":1}}",
            JsonOptions)!;

        expectation.UnknownFields.Should().BeNull();
        expectation.HttpRequest!.UnknownFields.Should().BeNull();
        expectation.HttpResponse!.UnknownFields.Should().BeNull();
        expectation.Times!.UnknownFields.Should().BeNull();
    }

    [Fact]
    public void TypedValue_Wins_AfterTheModelIsChanged()
    {
        var expectation = JsonSerializer.Deserialize<Expectation>(
            "{\"httpRequest\":{\"path\":\"/a\",\"paht\":\"/b\"},\"httpResponse\":{\"statusCode\":200}}", JsonOptions)!;
        expectation.HttpRequest!.Path = "/c";

        var output = JsonSerializer.Serialize(expectation, JsonOptions);

        AssertNoDuplicateKeys(output);
        var request = JsonNode.Parse(output)!["httpRequest"]!;
        request["path"]!.GetValue<string>().Should().Be("/c");
        request["paht"]!.GetValue<string>().Should().Be("/b");
    }

    [Fact]
    public void BodyAdditionalProperties_NeverRepeatATypedKey()
    {
        // Body's catch-all is public, so a user can fill it with a key the typed fields write.
        var body = Body.OfString("typed");
        body.AdditionalProperties = new Dictionary<string, JsonElement>
        {
            ["string"] = JsonSerializer.SerializeToElement("from the catch-all"),
            ["type"] = JsonSerializer.SerializeToElement("JSON"),
            ["subString"] = JsonSerializer.SerializeToElement(true),
            ["future"] = JsonSerializer.SerializeToElement(1),
        };

        var output = JsonSerializer.Serialize(body, JsonOptions);

        AssertNoDuplicateKeys(output);
        output.Should().Be("{\"type\":\"STRING\",\"string\":\"typed\",\"subString\":true,\"future\":1}");
    }

    // The client's options without its converters: the default contract, whose property names STJ matches.
    private static readonly JsonSerializerOptions DefaultContractOptions = WithoutConverters(JsonOptions);

    private static JsonSerializerOptions WithoutConverters(JsonSerializerOptions source)
    {
        var copy = new JsonSerializerOptions(source) { TypeInfoResolver = new DefaultJsonTypeInfoResolver() };
        copy.Converters.Clear();
        return copy;
    }

    public static IEnumerable<object[]> TypedProperties() =>
        ReachableModelTypes()
            .Where(t => CatchAll(t) is not null)
            .SelectMany(t => DefaultContractOptions.GetTypeInfo(t).Properties
                .Where(p => p.AttributeProvider?.IsDefined(typeof(JsonExtensionDataAttribute), false) != true)
                .Select(p => new object[] { t.FullName!, p.Name }));

    [Theory]
    [MemberData(nameof(TypedProperties))]
    public void TypedKey_NeverLandsInTheCatchAll(string typeName, string jsonName)
    {
        var type = typeof(Expectation).Assembly.GetType(typeName)!;
        var property = DefaultContractOptions.GetTypeInfo(type).Properties.Single(p => p.Name == jsonName);
        // null for anything that can hold it, otherwise the type's default value
        var value = Nullable.GetUnderlyingType(property.PropertyType) is null && property.PropertyType.IsValueType
            ? JsonSerializer.SerializeToNode(Activator.CreateInstance(property.PropertyType), property.PropertyType, JsonOptions)
            : null;
        var json = new JsonObject { [jsonName] = value, ["zzUnknownProbe"] = 1 }.ToJsonString();

        var model = JsonSerializer.Deserialize(json, type, JsonOptions)!;

        var unknown = (Dictionary<string, JsonElement>?)CatchAll(type)!.GetValue(model);
        unknown.Should().NotBeNull();
        unknown!.Keys.Should().Equal("zzUnknownProbe");
        AssertNoDuplicateKeys(JsonSerializer.Serialize(model, type, JsonOptions));
    }

    // ---------------------------------------------------------------------------------------------
    // Matcher values the model cannot hold go back as they came, never as "" (which matches any value)
    // ---------------------------------------------------------------------------------------------

    private static string RequestRoundTrip(string json) =>
        JsonSerializer.Serialize(JsonSerializer.Deserialize<HttpRequest>(json, JsonOptions), JsonOptions);

    [Theory]
    // a typo inside a matcher object, in each matcher map
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"vaule\":\"a\"}]}}")]
    [InlineData("{\"path\":\"/m\",\"queryStringParameters\":{\"q\":[{\"not\":true,\"value\":\"a\",\"qExtra\":1}]}}")]
    [InlineData("{\"path\":\"/m\",\"cookies\":{\"c\":{\"vaule\":\"a\"}}}")]
    // a schema matcher
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"schema\":{\"type\":\"string\",\"pattern\":\"^a$\"}}]}}")]
    [InlineData("{\"path\":\"/m\",\"cookies\":{\"c\":{\"schema\":{\"type\":\"string\",\"maxLength\":1}}}}")]
    // a date-time matcher with a key it does not know, or a value of another type
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"after\":\"now -1 hours\",\"zonee\":\"UTC\"}]}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"after\":\"now -1 hours\",\"applyTruncationLast\":\"yes\"}]}}")]
    // a value of another type, no value, a null
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"value\":5}]}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"not\":true}]}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[null]}}")]
    // a path or method object the plain string cannot hold
    [InlineData("{\"path\":{\"schema\":{\"type\":\"string\",\"pattern\":\"^/a$\"}},\"method\":{\"valeu\":\"GET\"}}")]
    public void MatcherObject_TheModelCannotHold_IsSentAsItCame(string json)
    {
        var output = RequestRoundTrip(json);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(output))
            .Should().BeTrue("the matcher must go back as it came, got:\n{0}", output);
    }

    [Theory]
    // keyToMultiValue entries in a form the matcher maps cannot hold as one list element
    [InlineData("{\"path\":\"/m\",\"queryStringParameters\":{\"q\":{\"parameterStyle\":\"FORM_EXPLODED\",\"values\":[\"a\",\"b\"]},\"r\":[\"x\"]}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":{\"vaule\":\"a\"},\"Y\":[\"y\"]}}")]
    [InlineData("{\"path\":\"/m/{id}\",\"pathParameters\":{\"id\":{\"parameterStyle\":\"SIMPLE\",\"values\":[\"1\"]},\"n\":\"2\"}}")]
    // the list form of each multi-value field
    [InlineData("{\"path\":\"/m\",\"headers\":[{\"name\":\"X\",\"values\":[\"a\"]}]}")]
    [InlineData("{\"path\":\"/m\",\"queryStringParameters\":[{\"name\":\"q\",\"values\":[{\"schema\":{\"type\":\"string\"}}]}]}")]
    [InlineData("{\"path\":\"/m\",\"cookies\":[{\"name\":\"c\",\"value\":\"v\"}]}")]
    [InlineData("{\"path\":\"/m/{id}\",\"pathParameters\":[{\"name\":\"id\",\"values\":[\"1\"]}]}")]
    // path and method objects the plain string would misread: a literal starting with '!', a date-time
    [InlineData("{\"path\":{\"not\":false,\"value\":\"!/bang\"},\"method\":{\"not\":false,\"value\":\"?GET\"}}")]
    [InlineData("{\"path\":{\"after\":\"now\"}}")]
    // a negated or optional empty value, which the plain "!" or "?" would not mean
    [InlineData("{\"path\":{\"not\":true,\"value\":\"\"},\"method\":{\"not\":true,\"value\":\"\"}}")]
    [InlineData("{\"path\":\"/m\",\"method\":{\"optional\":true,\"value\":\"\"}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"not\":true,\"value\":\"\"}]},\"cookies\":{\"c\":{\"not\":true,\"value\":\"\"}}}")]
    // the other string-typed fields that take an object form
    [InlineData("{\"path\":\"/m\",\"clientIp\":{\"not\":true,\"value\":\"10.0.0.0/8\"}}")]
    [InlineData("{\"path\":\"/m\",\"clientCertificate\":{\"subject\":{\"schema\":{\"type\":\"string\"}},\"issuer\":{\"not\":true,\"value\":\"CN=x\"},\"fingerprintSha256\":\"ab\"}}")]
    [InlineData("{\"path\":\"/m\",\"jwt\":{\"issuer\":{\"schema\":{\"type\":\"string\",\"pattern\":\"^a$\"}},\"audience\":{\"not\":true,\"value\":\"x\"},\"algorithm\":\"RS256\",\"claims\":{\"sub\":{\"not\":true,\"value\":\"x\"},\"role\":\"admin\"}}}")]
    // the same inside conditional and anyOf branches
    [InlineData("{\"if\":{\"path\":{\"schema\":{\"type\":\"string\"}}},\"then\":{\"clientIp\":{\"not\":true,\"value\":\"10.0.0.1\"}},\"else\":{\"headers\":[{\"name\":\"X\",\"values\":[\"a\"]}]}}")]
    [InlineData("{\"anyOf\":[{\"path\":{\"not\":false,\"value\":\"!/a\"}},{\"queryStringParameters\":{\"q\":{\"parameterStyle\":\"FORM\",\"values\":[\"a\"]}}}]}")]
    // not, socketAddress, protocol and body objects, which the model holds
    [InlineData("{\"not\":true,\"path\":\"/m\",\"socketAddress\":{\"host\":\"h\",\"port\":1,\"scheme\":\"HTTPS\"},\"protocol\":\"HTTP_2\",\"body\":{\"type\":\"JSON\",\"json\":\"{}\",\"not\":true}}")]
    public void RequestField_InAnObjectOrListForm_IsSentAsItCame(string json)
    {
        var output = RequestRoundTrip(json);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(output))
            .Should().BeTrue("the request must go back as it came, got:\n{0}", output);
    }

    [Fact]
    public void KeptValues_LoseToTypedValuesSetAfterReading()
    {
        var request = JsonSerializer.Deserialize<HttpRequest>(
            "{\"path\":\"/m\",\"clientIp\":{\"not\":true,\"value\":\"10.0.0.0/8\"},\"jwt\":{\"issuer\":{\"schema\":{}},\"claims\":{\"sub\":{\"not\":true,\"value\":\"x\"}}}," +
            "\"queryStringParameters\":{\"q\":{\"parameterStyle\":\"FORM\",\"values\":[\"a\"]}},\"cookies\":[{\"name\":\"c\",\"value\":\"v\"}]}",
            JsonOptions)!;
        request.ClientIp = "10.0.0.1";
        request.Jwt!.Issuer = "typed-issuer";
        request.Jwt.Claims!["sub"] = "typed-sub";
        request.QueryStringParameters!["q"] = new List<string> { "typed" };
        request.Cookies = new Dictionary<string, string> { ["c"] = "typed" };

        var output = JsonSerializer.Serialize(request, JsonOptions);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(output), JsonNode.Parse(
                "{\"path\":\"/m\",\"queryStringParameters\":{\"q\":[\"typed\"]},\"cookies\":{\"c\":\"typed\"},\"jwt\":{\"issuer\":\"typed-issuer\",\"claims\":{\"sub\":\"typed-sub\"}},\"clientIp\":\"10.0.0.1\"}"))
            .Should().BeTrue("every typed value wins, got:\n{0}", output);
    }

    [Fact]
    public void KeptValues_AreDropped_WhenTheirParentIsCleared()
    {
        var request = JsonSerializer.Deserialize<HttpRequest>(
            "{\"path\":\"/m\",\"jwt\":{\"issuer\":{\"schema\":{}}},\"queryStringParameters\":{\"q\":{\"parameterStyle\":\"FORM\",\"values\":[\"a\"]}}}",
            JsonOptions)!;
        request.Jwt = null;
        request.QueryStringParameters = null;

        JsonSerializer.Serialize(request, JsonOptions).Should().Be("{\"path\":\"/m\"}");
    }

    [Theory]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"not\":false,\"value\":\"!v\"}]}}", "{\"path\":\"/m\",\"headers\":{\"X\":[{\"not\":false,\"value\":\"!v\"}]}}")]
    [InlineData("{\"path\":\"/m\",\"headers\":{\"X\":[{\"value\":\"a\"}]}}", "{\"path\":\"/m\",\"headers\":{\"X\":[\"a\"]}}")]
    [InlineData("{\"path\":{\"not\":true,\"value\":\"/p\"}}", "{\"path\":\"!/p\"}")]
    public void MatcherObject_TheModelCanHold_IsWrittenAsBefore(string json, string expected)
    {
        RequestRoundTrip(json).Should().Be(expected);
    }

    [Fact]
    public void KeptPath_LosesToATypedPath()
    {
        var request = JsonSerializer.Deserialize<HttpRequest>("{\"path\":{\"schema\":{\"type\":\"string\"}}}", JsonOptions)!;
        request.Path.Should().BeNull();
        request.Path = "/typed";

        var output = JsonSerializer.Serialize(request, JsonOptions);

        output.Should().Be("{\"path\":\"/typed\"}");
    }

    [Fact]
    public void KeptMatcher_IsNotEqualToTheLiteralItsFieldsReadAs()
    {
        var schema = JsonSerializer.Deserialize<MatcherValue>("{\"schema\":{\"type\":\"string\"}}");
        var same = JsonSerializer.Deserialize<MatcherValue>("{\"schema\":{\"type\":\"string\"}}");
        var other = JsonSerializer.Deserialize<MatcherValue>("{\"schema\":{\"type\":\"integer\"}}");

        schema.Should().NotBe(MatcherValue.Literal(string.Empty));
        schema.Should().NotBe(other);
        schema.Should().Be(same);
        schema.GetHashCode().Should().Be(same.GetHashCode());
        schema.IsAmbiguous().Should().BeTrue();
        schema.ToString().Should().Be("{\"schema\":{\"type\":\"string\"}}");
    }

    [Fact]
    public void KeptMatcher_WithNot_KeepsTheRestOfTheObject()
    {
        var schema = JsonSerializer.Deserialize<MatcherValue>("{\"schema\":{\"type\":\"string\"}}");

        JsonSerializer.Serialize(schema.WithNot(true)).Should().Be("{\"schema\":{\"type\":\"string\"},\"not\":true}");
    }

    [Fact]
    public void PathParameterMatcherBuilder_CarriesASchemaPathParameter()
    {
        // Build() returns the builder's live request, so path parameters set on it are what the builder carries over.
        var builder = HttpRequest.Request().WithPath("/c/{id}/{n}");
        builder.Build().PathParameters = new Dictionary<string, List<JsonElement>>
        {
            ["id"] = new List<JsonElement> { JsonDocument.Parse("{\"schema\":{\"type\":\"string\"}}").RootElement }
        };
        var built = builder.WithPathParameterMatcher("n", MatcherValue.Literal("!x")).Build();

        var output = JsonNode.Parse(JsonSerializer.Serialize(built, JsonOptions))!;

        output["pathParameters"]!["id"]!.ToJsonString().Should().Be("[{\"schema\":{\"type\":\"string\"}}]");
    }

    [Theory]
    [InlineData("{\"type\":\"PARAMETERS\",\"parameters\":{\"p\":[{\"schema\":{\"type\":\"string\"}}]}}")]
    [InlineData("{\"type\":\"PARAMETERS\",\"parameters\":[{\"name\":\"p\",\"values\":[\"a\"]}]}")]
    [InlineData("{\"type\":\"MULTIPART\",\"fields\":{\"f\":[{\"vaule\":\"a\"}]},\"filenames\":{\"f\":[5]}}")]
    [InlineData("{\"type\":\"GRAPHQL\",\"query\":\"{ a }\",\"fields\":[\"a\",{\"b\":1}]}")]
    [InlineData("{\"type\":\"JSON_PATH\",\"jsonPath\":\"$.a\",\"dateTime\":{\"after\":\"now\",\"zonee\":\"UTC\"}}")]
    public void BodyValue_TheModelCannotHold_IsSentAsItCame(string json)
    {
        var output = JsonSerializer.Serialize(JsonSerializer.Deserialize<Body>(json, JsonOptions), JsonOptions);

        AssertNoDuplicateKeys(output);
        JsonNode.DeepEquals(JsonNode.Parse(json), JsonNode.Parse(output))
            .Should().BeTrue("the body value must go back as it came, got:\n{0}", output);
    }

    // ---------------------------------------------------------------------------------------------
    // Send paths: a retrieved expectation upserted again, the forward object callback
    // ---------------------------------------------------------------------------------------------

    [Fact]
    public void RetrievedExpectation_SentBack_KeepsFieldsThisModelDoesNotKnow()
    {
        var handler = new RecordingHandler(
            "[{\"id\":\"e1\",\"serverAddedField\":{\"k\":[1,2]},\"httpRequest\":{\"path\":\"/r\",\"newMatcher\":true},\"httpResponse\":{\"statusCode\":200,\"newAction\":\"x\"}}]");
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));

        var retrieved = client.RetrieveActiveExpectations();
        client.Upsert(retrieved.ToArray());

        var sent = JsonNode.Parse(handler.Bodies.Last())!.AsArray()[0]!;
        sent["serverAddedField"]!["k"]!.AsArray().Count.Should().Be(2);
        sent["httpRequest"]!["newMatcher"]!.GetValue<bool>().Should().BeTrue();
        sent["httpResponse"]!["newAction"]!.GetValue<string>().Should().Be("x");
    }

    [Fact]
    public void ForwardObjectCallback_KeepsRequestFieldsThisModelDoesNotKnow()
    {
        var client = new MockServerClient("http://localhost:1080", new HttpClient(new RecordingHandler("[]")));
        var ws = new BreakpointWebSocketClient();
        ws.SetClientIdForTest("test-client");
        client.SetBreakpointWebSocketForTest(ws);
        JsonObject? reply = null;
        ws.SetSendInterceptorForTest((_, valueJson) => reply = JsonNode.Parse(valueJson)!.AsObject());
        client.MockWithForwardCallback(HttpRequest.Request().WithPath("/fwd").Build(), request =>
        {
            request.Path = "/rewritten";
            return request;
        });

        var frame = new JsonObject
        {
            ["method"] = "GET",
            ["path"] = "/fwd",
            ["serverOnlyField"] = new JsonObject { ["big"] = JsonNode.Parse("123456789012345678901234567890") },
            ["headers"] = new JsonObject { ["WebSocketCorrelationId"] = new JsonArray("corr-unknown") }
        };
        ws.ProcessMessage(new JsonObject { ["type"] = "org.mockserver.model.HttpRequest", ["value"] = frame.ToJsonString() }.ToJsonString());

        reply.Should().NotBeNull();
        reply!["path"]!.GetValue<string>().Should().Be("/rewritten");
        reply.ToJsonString().Should().Contain("\"serverOnlyField\":{\"big\":123456789012345678901234567890}");
    }

    private sealed class RecordingHandler : HttpMessageHandler
    {
        private readonly string _answer;
        public List<string> Bodies { get; } = new();

        public RecordingHandler(string answer) => _answer = answer;

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            Bodies.Add(request.Content is null ? "" : await request.Content.ReadAsStringAsync(cancellationToken));
            return new HttpResponseMessage(System.Net.HttpStatusCode.OK) { Content = new StringContent(_answer) };
        }
    }

    // ---------------------------------------------------------------------------------------------

    private static IEnumerable<string> Keys(JsonNode node) => node.AsObject().Select(kv => kv.Key);

    private static void AssertNoDuplicateKeys(string json)
    {
        using var doc = JsonDocument.Parse(json);
        Check(doc.RootElement, "$");

        static void Check(JsonElement element, string path)
        {
            if (element.ValueKind == JsonValueKind.Object)
            {
                var names = new HashSet<string>(StringComparer.Ordinal);
                foreach (var property in element.EnumerateObject())
                {
                    names.Add(property.Name).Should().BeTrue("key {0} is written twice at {1}", property.Name, path);
                    Check(property.Value, path + "." + property.Name);
                }
            }
            else if (element.ValueKind == JsonValueKind.Array)
            {
                var i = 0;
                foreach (var item in element.EnumerateArray())
                {
                    Check(item, $"{path}[{i++}]");
                }
            }
        }
    }
}
