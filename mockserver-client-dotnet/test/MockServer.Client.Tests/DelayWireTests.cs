using System.Net;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using FluentAssertions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.Tests;

/// <summary>
/// What a <see cref="Delay"/> sends, captured from the expectation the client PUTs. Only the fields the caller
/// set are sent; the server applies its defaults (timeUnit MILLISECONDS, value 0) to the rest.
/// </summary>
public class DelayWireTests
{
    private sealed class CapturingHandler : HttpMessageHandler
    {
        public List<string> Bodies { get; } = new();

        protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage request, CancellationToken cancellationToken)
        {
            if (request.Content != null)
                Bodies.Add(await request.Content.ReadAsStringAsync(cancellationToken));
            return new HttpResponseMessage(HttpStatusCode.Created)
            {
                Content = new StringContent("[]", Encoding.UTF8, "application/json")
            };
        }
    }

    private static JsonNode? SentDelay(Delay delay)
    {
        var handler = new CapturingHandler();
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));
        var response = HttpResponse.Response().WithStatusCode(200).Build();
        response.Delay = delay;

        client.When(HttpRequest.Request().WithPath("/p").Build()).Respond(response);

        handler.Bodies.Should().ContainSingle();
        var sent = JsonNode.Parse(handler.Bodies[0])!;
        return (sent is JsonArray array ? array[0] : sent)!["httpResponse"]!["delay"];
    }

    private static void ShouldSend(Delay delay, string expectedJson)
    {
        var sent = SentDelay(delay);
        JsonNode.DeepEquals(sent, JsonNode.Parse(expectedJson))
            .Should().BeTrue($"expected {expectedJson} but sent {sent?.ToJsonString()}");
    }

    [Fact]
    public void Value_Only_LeavesTimeUnitOut()
    {
        ShouldSend(new Delay { Value = 500 }, "{\"value\":500}");
    }

    [Fact]
    public void TimeUnit_Only_LeavesValueOut()
    {
        ShouldSend(new Delay { TimeUnit = TimeUnit.SECONDS }, "{\"timeUnit\":\"SECONDS\"}");
    }

    [Fact]
    public void Nothing_Set_SendsAnEmptyDelay()
    {
        ShouldSend(new Delay(), "{}");
    }

    [Fact]
    public void Distribution_Only_LeavesTimeUnitAndValueOut()
    {
        ShouldSend(
            new Delay { Distribution = new DelayDistribution { Type = DelayDistributionType.UNIFORM, Min = 10, Max = 20 } },
            "{\"distribution\":{\"type\":\"UNIFORM\",\"min\":10,\"max\":20}}");
    }

    [Fact]
    public void Template_Only_LeavesTimeUnitAndValueOut()
    {
        ShouldSend(
            new Delay { Template = "$request.body.length()", TemplateType = TemplateType.VELOCITY },
            "{\"template\":\"$request.body.length()\",\"templateType\":\"VELOCITY\"}");
    }

    [Fact]
    public void Explicit_Default_Values_Are_Sent_Because_The_Caller_Set_Them()
    {
        ShouldSend(new Delay { TimeUnit = TimeUnit.MILLISECONDS, Value = 0 }, "{\"timeUnit\":\"MILLISECONDS\",\"value\":0}");
    }

    [Fact]
    public void Builder_WithDelay_Sends_Both_Fields()
    {
        var handler = new CapturingHandler();
        var client = new MockServerClient("http://localhost:1080", new HttpClient(handler));

        client.When(HttpRequest.Request().WithPath("/p").Build())
            .Respond(HttpResponse.Response().WithDelay(TimeUnit.SECONDS, 2).Build());

        var sent = JsonNode.Parse(handler.Bodies.Single())!;
        var delay = (sent is JsonArray array ? array[0] : sent)!["httpResponse"]!["delay"];
        JsonNode.DeepEquals(delay, JsonNode.Parse("{\"timeUnit\":\"SECONDS\",\"value\":2}")).Should().BeTrue(delay?.ToJsonString());
    }

    [Fact]
    public void Unset_Properties_Read_As_The_Server_Defaults()
    {
        var delay = new Delay();

        delay.TimeUnit.Should().Be(TimeUnit.MILLISECONDS);
        delay.Value.Should().Be(0);
    }

    [Theory]
    [InlineData("{\"value\":0}")]
    [InlineData("{\"timeUnit\":\"MICROSECONDS\",\"value\":5}")]
    [InlineData("{\"timeUnit\":\"NANOSECONDS\"}")]
    [InlineData("{}")]
    public void Received_Delay_Is_Resent_As_It_Was(string json)
    {
        var delay = JsonSerializer.Deserialize<Delay>(json)!;

        JsonNode.DeepEquals(JsonNode.Parse(JsonSerializer.Serialize(delay)), JsonNode.Parse(json))
            .Should().BeTrue(JsonSerializer.Serialize(delay));
    }

    [Fact]
    public void Received_Fields_Are_Readable()
    {
        var delay = JsonSerializer.Deserialize<Delay>("{\"timeUnit\":\"MICROSECONDS\",\"value\":5}")!;

        delay.TimeUnit.Should().Be(TimeUnit.MICROSECONDS);
        delay.Value.Should().Be(5);
    }
}
