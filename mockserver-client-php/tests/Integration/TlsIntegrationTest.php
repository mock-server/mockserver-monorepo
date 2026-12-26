<?php

declare(strict_types=1);

namespace MockServer\Tests\Integration;

use GuzzleHttp\RequestOptions;
use MockServer\Exception\ConnectionException;
use MockServer\HttpRequest;
use MockServer\HttpResponse;
use MockServer\MockServerClient;
use PHPUnit\Framework\TestCase;

/**
 * Live TLS tests for the HTTP control plane.
 *
 * MOCKSERVER_TLS_URL names a MockServer whose CA is test-fixtures/tls/ca.pem;
 * MOCKSERVER_MTLS_URL names one that also requires a client certificate signed
 * by that CA. See test-fixtures/tls/README.md for how to start both.
 */
class TlsIntegrationTest extends TestCase
{
    private static function fixture(string $name): string
    {
        return dirname(__DIR__, 3) . '/test-fixtures/tls/' . $name;
    }

    /**
     * @return array{0: string, 1: int}
     */
    private function server(string $envName): array
    {
        $url = getenv($envName);
        if ($url === false || $url === '') {
            if (getenv('MOCKSERVER_REQUIRE_SERVER') === 'true') {
                self::fail("MOCKSERVER_REQUIRE_SERVER=true but {$envName} is not set — refusing to skip.");
            }
            $this->markTestSkipped("{$envName} not set — skipping TLS integration tests.");
        }
        $parsed = parse_url($url);
        return [$parsed['host'] ?? 'localhost', $parsed['port'] ?? 443];
    }

    private function roundTrip(MockServerClient $client, string $path): void
    {
        $client->when(HttpRequest::request()->path($path))
            ->respond(HttpResponse::response()->statusCode(200));
        $this->assertCount(1, $client->retrieveActiveExpectations(HttpRequest::request()->path($path)));
        $client->clear(HttpRequest::request()->path($path));
    }

    public function testHttpsWithTrustedCaSucceeds(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_TLS_URL');
        $client = new MockServerClient($host, $port, secure: true, caCertPath: self::fixture('ca.pem'));

        $this->roundTrip($client, '/tls-live-trusted-ca');
    }

    public function testHttpsRejectsServerNotSignedByConfiguredCa(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_TLS_URL');
        $client = new MockServerClient($host, $port, secure: true, caCertPath: self::fixture('other-ca.pem'));

        $this->expectException(ConnectionException::class);
        $this->expectExceptionMessageMatches('/cURL error 60: /');
        $client->reset();
    }

    public function testHttpsRejectsUntrustedServerByDefault(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_TLS_URL');
        $client = new MockServerClient($host, $port, secure: true);

        $this->expectException(ConnectionException::class);
        $this->expectExceptionMessageMatches('/cURL error 60: /');
        $client->reset();
    }

    public function testVerifyFalseAcceptsUntrustedServer(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_TLS_URL');
        $client = new MockServerClient($host, $port, secure: true, guzzleOptions: [RequestOptions::VERIFY => false]);

        $this->roundTrip($client, '/tls-live-insecure');
    }

    public function testMutualTlsWithClientCertificateSucceeds(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_MTLS_URL');
        $client = new MockServerClient(
            $host,
            $port,
            secure: true,
            caCertPath: self::fixture('ca.pem'),
            clientCertPath: self::fixture('leaf-cert.pem'),
            clientKeyPath: self::fixture('leaf-key.pem'),
        );

        $this->roundTrip($client, '/tls-live-mtls');
    }

    public function testMutualTlsWithoutClientCertificateFails(): void
    {
        [$host, $port] = $this->server('MOCKSERVER_MTLS_URL');
        $client = new MockServerClient($host, $port, secure: true, caCertPath: self::fixture('ca.pem'));

        $this->expectException(ConnectionException::class);
        $this->expectExceptionMessageMatches('/certificate required/');
        $client->reset();
    }
}
