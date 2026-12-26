# frozen_string_literal: true

require 'mockserver-client'
require 'net/http'
require 'securerandom'
require 'uri'

# Live TLS tests against a real MockServer. MOCKSERVER_TLS_URL names a MockServer whose CA is
# test-fixtures/tls/ca.pem; see test-fixtures/tls/README.md for how to start it. The Ruby client has
# no client-certificate option, so there is no mTLS case.
RSpec.describe 'TLS integration', :integration do
  fixtures = File.expand_path('../../test-fixtures/tls', __dir__)
  ca = File.join(fixtures, 'ca.pem')
  other_ca = File.join(fixtures, 'other-ca.pem')

  before(:context) do
    url = ENV.fetch('MOCKSERVER_TLS_URL', '')
    if url.empty?
      raise 'MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_TLS_URL is not set' if ENV['MOCKSERVER_REQUIRE_SERVER'] == 'true'

      skip 'MOCKSERVER_TLS_URL not set'
    end
    @tls_uri = URI(url)
  end

  def tls_client(**options)
    MockServer::Client.new(@tls_uri.host, @tls_uri.port, secure: true, **options)
  end

  def round_trip(client)
    path = "/tls-live-#{SecureRandom.uuid}"
    client.upsert(MockServer::Expectation.new(
                    http_request: MockServer::HttpRequest.request(path: path),
                    http_response: MockServer::HttpResponse.response(status_code: 200)
                  ))
    expect(client.retrieve_active_expectations(request: MockServer::HttpRequest.request(path: path)).length).to eq(1)
    client.clear(MockServer::HttpRequest.request(path: path))
  end

  it 'succeeds with the MockServer CA trusted' do
    round_trip(tls_client(ca_cert_path: ca))
  end

  it 'rejects a server not signed by the configured CA' do
    expect { tls_client(ca_cert_path: other_ca).reset }
      .to raise_error(MockServer::ConnectionError, /TLS error/)
  end

  it 'rejects an untrusted server by default' do
    expect { tls_client.reset }.to raise_error(MockServer::ConnectionError, /TLS error/)
  end

  it 'accepts an untrusted server with tls_verify false' do
    round_trip(tls_client(tls_verify: false))
  end

  it 'runs an object callback over a WebSocket that trusts the configured CA' do
    client = tls_client(ca_cert_path: ca)
    path = "/tls-live-callback-#{SecureRandom.uuid}"
    client.mock_with_callback(
      MockServer::HttpRequest.request(path: path),
      ->(_request) { MockServer::HttpResponse.response(status_code: 201, body: 'from callback') }
    )

    http = Net::HTTP.new(@tls_uri.host, @tls_uri.port)
    http.use_ssl = true
    http.ca_file = ca
    response = http.request(Net::HTTP::Get.new(path))

    expect(response.code).to eq('201')
    expect(response.body).to eq('from callback')
  ensure
    client&.clear(MockServer::HttpRequest.request(path: path)) if path
    client&.close
  end
end
