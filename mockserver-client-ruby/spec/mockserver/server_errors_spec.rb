# frozen_string_literal: true

require 'json'

# Every case in test-fixtures/errors, answered as a 10.x server answers it (JSON,
# because the client asks for it) and as an older server does (text), reaches
# the caller as the same error with the server's own words.
RSpec.describe 'MockServer server errors from the shared fixtures' do
  fixtures_dir = File.expand_path('../../../test-fixtures/errors', __dir__)
  cases = Dir.glob(File.join(fixtures_dir, '*.json')).sort.map { |file| JSON.parse(File.read(file)) }

  let(:base_url) { 'http://localhost:1080' }
  let(:client) { MockServer::Client.new('localhost', 1080) }

  after { client.close }

  verify_operations = ['PUT /mockserver/verify', 'PUT /mockserver/verifySequence'].freeze

  operation_of = lambda do |fixture|
    next fixture['operation'] if fixture.key?('operation')

    "#{fixture['request']['method']} #{fixture['request']['path'].split('?', 2).first}"
  end

  # The real call for the operations that have one; for any other operation,
  # reset, which turns every answer from 400 up into a ServerError, stands in,
  # since the case proves how the client shows an error, not the route.
  def call_for(client, operation)
    case operation
    when 'PUT /mockserver/expectation'
      client.when(MockServer::HttpRequest.new(path: '/orders')).respond(MockServer::HttpResponse.new(status_code: 200))
    when 'PUT /mockserver/verify'
      client.verify(MockServer::HttpRequest.new(method: 'GET', path: '/orders'))
    when 'PUT /mockserver/verifySequence'
      client.verify_sequence(MockServer::HttpRequest.new(path: '/login'), MockServer::HttpRequest.new(path: '/orders'))
    else
      client.reset
    end
  end

  def error_from(client, operation)
    call_for(client, operation)
    raise 'no error was raised'
  rescue MockServer::Error => e
    e
  end

  it 'reads the shared fixtures' do
    expect(cases).not_to be_empty
  end

  cases.each do |fixture|
    expected = fixture['response']
    operation = operation_of.call(fixture)
    failed_verification = expected['status'] == 406 && verify_operations.include?(operation)

    it "raises the JSON error for #{fixture['description']} with the server's text" do
      body = JSON.generate(expected['json'])
      stub = stub_request(:any, %r{\A#{Regexp.escape(base_url)}/})
             .with(headers: { 'Accept' => 'application/json' })
             .to_return(status: expected['status'], body: body,
                        headers: { 'Content-Type' => 'application/json; charset=utf-8' })

      error = error_from(client, operation)

      expect(stub).to have_been_requested
      expect(error.message).to eq(expected['json']['text'])
      if failed_verification
        expect(error).to be_a(MockServer::VerificationError)
      else
        expect(error.class).to eq(MockServer::ServerError)
        expect(error.status).to eq(expected['status'])
        expect(error.kind).to eq(expected['json']['kind'])
        expect(error.fix).to eq(expected['json']['fix'])
        expect(error.body).to eq(body)
        expect(JSON.parse(error.body)).to eq(expected['json'])
        expect(error.problems).to eq(expected['json']['problems'] || [])
      end
    end

    it "raises the text error for #{fixture['description']} from an older server as it was sent" do
      stub_request(:any, %r{\A#{Regexp.escape(base_url)}/})
        .to_return(status: expected['status'], body: expected['text'],
                   headers: { 'Content-Type' => expected['contentTypeWithoutAccept'] })

      error = error_from(client, operation)

      expect(error.message).to eq(expected['text'])
      if failed_verification
        expect(error).to be_a(MockServer::VerificationError)
      else
        expect(error.class).to eq(MockServer::ServerError)
        expect(error.status).to eq(expected['status'])
        expect(error.kind).to be_nil
        expect(error.problems).to eq([])
        expect(error.fix).to be_nil
        expect(error.body).to eq(expected['text'])
      end
    end
  end

  it 'names the status when an error has no body' do
    stub_request(:put, "#{base_url}/mockserver/verify").to_return(status: 404, body: '')

    expect { client.verify(MockServer::HttpRequest.new(path: '/orders')) }
      .to raise_error(MockServer::ServerError, 'HTTP 404') { |e| expect(e.status).to eq(404) }
  end

  it "uses an older server's JSON error field as the message" do
    stub_request(:put, "#{base_url}/mockserver/loadScenario/start")
      .to_return(status: 403, body: '{"error":"load generation not enabled"}')

    expect { client.start_load_scenarios('smoke') }
      .to raise_error(MockServer::ServerError, 'load generation not enabled') { |e| expect(e.kind).to be_nil }
  end

  it 'treats a verify answered 200 as a server error, not a pass' do
    stub_request(:put, "#{base_url}/mockserver/verify").to_return(status: 200, body: '')

    expect { client.verify(MockServer::HttpRequest.new(path: '/orders')) }
      .to raise_error(MockServer::ServerError, 'HTTP 200') { |e|
        expect(e.class).to eq(MockServer::ServerError)
        expect(e).not_to be_a(MockServer::VerificationError)
        expect(e.status).to eq(200)
      }
  end

  it 'cuts a long error body with a marker' do
    max = MockServer::ServerError::MAX_ERROR_BODY
    stub_request(:put, "#{base_url}/mockserver/verify").to_return(status: 500, body: 'x' * (max + 10))
    expected = "#{'x' * max}\n[truncated by the client]"

    expect { client.verify(MockServer::HttpRequest.new(path: '/orders')) }
      .to raise_error(MockServer::ServerError) { |e|
        expect(e.message).to eq(expected)
        expect(e.body).to eq(expected)
      }
  end

  it 'keeps an error body of exactly the cap unchanged' do
    max = MockServer::ServerError::MAX_ERROR_BODY
    stub_request(:put, "#{base_url}/mockserver/verify").to_return(status: 500, body: 'x' * max)

    expect { client.verify(MockServer::HttpRequest.new(path: '/orders')) }
      .to raise_error(MockServer::ServerError) { |e|
        expect(e.message).to eq('x' * max)
        expect(e.body).to eq('x' * max)
      }
  end

  it 'cuts a multi-byte body read from a real socket on a character boundary, replacing invalid bytes' do
    require 'socket'
    max = MockServer::ServerError::MAX_ERROR_BODY
    body = "\xFF".b + ('x' * (max - 2)).b + 'é'.b + ('y' * 10).b
    server = TCPServer.new('127.0.0.1', 0)
    port = server.addr[1]
    thread = Thread.new do
      socket = server.accept
      length = 0
      while (line = socket.gets) && line != "\r\n"
        length = line.split(':', 2)[1].to_i if line.downcase.start_with?('content-length:')
      end
      socket.read(length)
      socket.write("HTTP/1.1 500 Internal Server Error\r\nContent-Type: text/plain\r\n" \
                   "Content-Length: #{body.bytesize}\r\nConnection: close\r\n\r\n")
      socket.write(body)
      socket.close
    end
    WebMock.allow_net_connect!
    socket_client = MockServer::Client.new('127.0.0.1', port)
    begin
      expected = "\uFFFD#{'x' * (max - 2)}é\n[truncated by the client]"
      expect { socket_client.verify(MockServer::HttpRequest.new(path: '/orders')) }
        .to raise_error(MockServer::ServerError) { |e|
          expect(e.message).to eq(expected)
          expect(e.body).to eq(expected)
          expect(e.message.encoding).to eq(Encoding::UTF_8)
          expect(e.message).to be_valid_encoding
        }
    ensure
      socket_client.close
      WebMock.disable_net_connect!
      thread.join(5)
      server.close
    end
  end

  it 'keeps a connection failure apart from a server error' do
    stub_request(:put, "#{base_url}/mockserver/verify").to_raise(Errno::ECONNREFUSED)

    expect { client.verify(MockServer::HttpRequest.new(path: '/orders')) }
      .to raise_error(MockServer::ConnectionError) { |e| expect(e).not_to be_a(MockServer::ServerError) }
  end
end
