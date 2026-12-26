using System.Security.Authentication;
using FluentAssertions;
using MockServer.Client.Models;
using Xunit;

namespace MockServer.Client.IntegrationTests;

/// <summary>
/// Live TLS tests for the HTTP control plane. MOCKSERVER_TLS_URL names a MockServer whose CA is
/// test-fixtures/tls/ca.pem; MOCKSERVER_MTLS_URL names one that also requires a client certificate
/// signed by that CA. See test-fixtures/tls/README.md for how to start both.
/// </summary>
[Collection("Integration")]
public class TlsIntegrationTests
{
    private static string Fixture(string name) => Path.Combine(AppContext.BaseDirectory, "tls", name);

    private static Uri Server(string envName)
    {
        var url = Environment.GetEnvironmentVariable(envName);
        if (string.IsNullOrEmpty(url)
            && Environment.GetEnvironmentVariable("MOCKSERVER_REQUIRE_SERVER") == "true")
        {
            throw new InvalidOperationException(
                $"MOCKSERVER_REQUIRE_SERVER=true but {envName} is not set — refusing to skip.");
        }
        Skip.If(string.IsNullOrEmpty(url), $"{envName} not set; skipping TLS integration test.");
        return new Uri(url!);
    }

    // Under TLS 1.3 the server rejects a missing client certificate after the client's handshake
    // completes, so the failure is a TLS alert on the first read, not an AuthenticationException.
    private static bool IsClientCertificateRejection(Exception error)
    {
        for (var e = error; e != null; e = e.InnerException)
        {
            if (e is AuthenticationException
                || e.Message.Contains("certificate required", StringComparison.OrdinalIgnoreCase)
                || e.Message.Contains("alert", StringComparison.OrdinalIgnoreCase))
                return true;
        }
        return false;
    }

    private static void RoundTrip(MockServerClient client, string path)
    {
        client.When(HttpRequest.Request().WithPath(path))
            .Respond(HttpResponse.Response().WithStatusCode(200));
        client.RetrieveActiveExpectations(HttpRequest.Request().WithPath(path)).Should().HaveCount(1);
        client.Clear(HttpRequest.Request().WithPath(path));
    }

    [SkippableFact]
    public void Https_WithTrustedCa_Succeeds()
    {
        var uri = Server("MOCKSERVER_TLS_URL");
        using var client = new MockServerClientBuilder(uri.Host, uri.Port)
            .WithCaCertificate(Fixture("ca.pem"))
            .Build();

        RoundTrip(client, "/tls-live-trusted-ca");
    }

    [SkippableFact]
    public void Https_RejectsServerNotSignedByConfiguredCa()
    {
        var uri = Server("MOCKSERVER_TLS_URL");
        using var client = new MockServerClientBuilder(uri.Host, uri.Port)
            .WithCaCertificate(Fixture("other-ca.pem"))
            .Build();

        client.Invoking(c => c.Reset()).Should().Throw<HttpRequestException>()
            .WithInnerException<AuthenticationException>();
    }

    [SkippableFact]
    public void Https_RejectsUntrustedServerByDefault()
    {
        var uri = Server("MOCKSERVER_TLS_URL");
        using var client = new MockServerClient(uri.Host, uri.Port, secure: true);

        client.Invoking(c => c.Reset()).Should().Throw<HttpRequestException>()
            .WithInnerException<AuthenticationException>();
    }

    [SkippableFact]
    public void Insecure_CallerSuppliedHttpClientAcceptsUntrustedServer()
    {
        var uri = Server("MOCKSERVER_TLS_URL");
        using var handler = new HttpClientHandler
        {
            ServerCertificateCustomValidationCallback = HttpClientHandler.DangerousAcceptAnyServerCertificateValidator,
        };
        using var httpClient = new HttpClient(handler);
        using var client = new MockServerClient($"https://{uri.Host}:{uri.Port}", httpClient);

        RoundTrip(client, "/tls-live-insecure");
    }

    [SkippableFact]
    public void MutualTls_WithClientCertificate_Succeeds()
    {
        var uri = Server("MOCKSERVER_MTLS_URL");
        using var client = new MockServerClientBuilder(uri.Host, uri.Port)
            .WithCaCertificate(Fixture("ca.pem"))
            .WithClientCertificate(Fixture("leaf-cert.pem"), Fixture("leaf-key.pem"))
            .Build();

        RoundTrip(client, "/tls-live-mtls");
    }

    [SkippableFact]
    public void MutualTls_WithoutClientCertificate_Fails()
    {
        var uri = Server("MOCKSERVER_MTLS_URL");
        using var client = new MockServerClientBuilder(uri.Host, uri.Port)
            .WithCaCertificate(Fixture("ca.pem"))
            .Build();

        client.Invoking(c => c.Reset()).Should().Throw<HttpRequestException>()
            .Where(e => IsClientCertificateRejection(e));
    }
}
