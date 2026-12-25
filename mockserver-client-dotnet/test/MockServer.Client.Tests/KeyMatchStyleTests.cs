using System.Text.Json;
using System.Text.Json.Nodes;
using FluentAssertions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// <c>keyMatchStyle</c> is a string entry inside the object form of headers, query-string parameters and
/// path parameters. Read as a name, it re-sends as <c>"keyMatchStyle":["MATCHING_KEY"]</c>, which the
/// server rejects with 400; and in path parameters it failed the decode of the whole request.
/// </summary>
public class KeyMatchStyleTests
{
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        DefaultIgnoreCondition = System.Text.Json.Serialization.JsonIgnoreCondition.WhenWritingNull,
        PropertyNamingPolicy = JsonNamingPolicy.CamelCase,
        Converters = { new HttpRequestConverter() }
    };

    // The shape a MockServer returns from retrieveActiveExpectations for a keyMatchStyle matcher.
    private const string RetrievedList = """
        [ {
          "httpRequest" : {
            "path" : "/k/{id}",
            "pathParameters" : { "keyMatchStyle" : "MATCHING_KEY", "id" : [ "[0-9]+" ] },
            "queryStringParameters" : { "keyMatchStyle" : "MATCHING_KEY", "q" : [ "1" ] },
            "headers" : { "keyMatchStyle" : "MATCHING_KEY", "X-A" : [ "b" ] }
          },
          "httpResponse" : { "body" : "ok" }
        }, {
          "httpRequest" : { "path" : "/plain" },
          "httpResponse" : { "body" : "plain" }
        } ]
        """;

    [Fact]
    public void RetrievedListDecodesWithTheStyleOutOfTheNameMaps()
    {
        var list = JsonSerializer.Deserialize<List<Expectation>>(RetrievedList, JsonOptions)!;

        list.Should().HaveCount(2);
        var request = list[0].HttpRequest!;
        request.HeaderKeyMatchStyle.Should().Be(KeyMatchStyle.MATCHING_KEY);
        request.QueryStringParameterKeyMatchStyle.Should().Be(KeyMatchStyle.MATCHING_KEY);
        request.PathParameterKeyMatchStyle.Should().Be(KeyMatchStyle.MATCHING_KEY);
        request.Headers.Should().NotContainKey("keyMatchStyle").And.ContainKey("X-A");
        request.QueryStringParameters.Should().NotContainKey("keyMatchStyle").And.ContainKey("q");
        request.PathParameters.Should().NotContainKey("keyMatchStyle").And.ContainKey("id");
    }

    [Fact]
    public void RetrievedStyleReSendsAsAString()
    {
        var list = JsonSerializer.Deserialize<List<Expectation>>(RetrievedList, JsonOptions)!;
        var node = JsonSerializer.SerializeToNode(list[0].HttpRequest, JsonOptions)!;

        foreach (var field in new[] { "headers", "queryStringParameters", "pathParameters" })
        {
            node[field]!["keyMatchStyle"]!.GetValueKind().Should().Be(JsonValueKind.String, field);
            node[field]!["keyMatchStyle"]!.GetValue<string>().Should().Be("MATCHING_KEY", field);
        }
        node["headers"]!["X-A"]!.ToJsonString().Should().Be("[\"b\"]");
        JsonNode.DeepEquals(node["pathParameters"]!["id"], JsonNode.Parse("[\"[0-9]+\"]")).Should().BeTrue();
    }

    [Fact]
    public void BuilderSendsTheStyleBesideTheEntries()
    {
        var request = new HttpRequestBuilder()
            .WithPath("/k/{id}")
            .WithHeader("X-A", "b")
            .WithHeaderKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)
            .WithQueryStringParameterMatcher("q", MatcherValue.Literal("!1"))
            .WithQueryStringParameterKeyMatchStyle(KeyMatchStyle.SUB_SET)
            .WithPathParameterKeyMatchStyle(KeyMatchStyle.MATCHING_KEY)
            .Build();
        var node = JsonSerializer.SerializeToNode(request, JsonOptions)!;

        JsonNode.DeepEquals(node["headers"], JsonNode.Parse("""{"X-A":["b"],"keyMatchStyle":"MATCHING_KEY"}""")).Should().BeTrue(node.ToJsonString());
        node["queryStringParameters"]!["keyMatchStyle"]!.GetValue<string>().Should().Be("SUB_SET");
        node["queryStringParameters"]!["q"]![0]!.GetValueKind().Should().Be(JsonValueKind.Object);
        // a style with no entries is still sent, as the schema allows
        node["pathParameters"]!.ToJsonString().Should().Be("""{"keyMatchStyle":"MATCHING_KEY"}""");
    }

    // A value from a newer server must not become a header named keyMatchStyle (a 400 on re-send): it is
    // kept as raw text and sent back unchanged.
    [Theory]
    [InlineData("headers")]
    [InlineData("queryStringParameters")]
    [InlineData("pathParameters")]
    public void UnknownStyleIsKeptVerbatimNotReadAsAName(string field)
    {
        var json = "{\"" + field + "\":{\"keyMatchStyle\":\"A_VALUE_FROM_A_NEWER_SERVER\",\"X-A\":[\"b\"]}}";
        var request = JsonSerializer.Deserialize<HttpRequest>(json, JsonOptions)!;

        switch (field)
        {
            case "headers":
                request.Headers.Should().NotContainKey("keyMatchStyle").And.ContainKey("X-A");
                request.HeaderKeyMatchStyle.Should().BeNull();
                break;
            case "queryStringParameters":
                request.QueryStringParameters.Should().NotContainKey("keyMatchStyle").And.ContainKey("X-A");
                request.QueryStringParameterKeyMatchStyle.Should().BeNull();
                break;
            default:
                request.PathParameters.Should().NotContainKey("keyMatchStyle").And.ContainKey("X-A");
                request.PathParameterKeyMatchStyle.Should().BeNull();
                break;
        }
        var node = JsonSerializer.SerializeToNode(request, JsonOptions)!;
        JsonNode.DeepEquals(node, JsonNode.Parse(json)).Should().BeTrue(node.ToJsonString());
    }

    [Fact]
    public void NoStyleLeavesTheWireUnchanged()
    {
        var request = new HttpRequestBuilder().WithPath("/p").WithHeader("X-A", "b").WithQueryStringParameter("q", "1").Build();
        JsonSerializer.Serialize(request, JsonOptions)
            .Should().Be("""{"path":"/p","queryStringParameters":{"q":["1"]},"headers":{"X-A":["b"]}}""");
    }

    [Fact]
    public void ConnectionOptionsChunkAndCloseSocketDelayRoundTrip()
    {
        const string json = """{"chunkSize":8,"chunkDelay":{"timeUnit":"MILLISECONDS","value":5},"closeSocketDelay":{"timeUnit":"MILLISECONDS","value":20}}""";
        var options = JsonSerializer.Deserialize<ConnectionOptions>(json, JsonOptions)!;

        options.ChunkSize.Should().Be(8);
        options.ChunkDelay!.Value.Should().Be(5);
        options.CloseSocketDelay!.Value.Should().Be(20);
        JsonNode.DeepEquals(JsonSerializer.SerializeToNode(options, JsonOptions), JsonNode.Parse(json)).Should().BeTrue();
    }
}
