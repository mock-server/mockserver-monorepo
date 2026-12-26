# frozen_string_literal: true

require 'spec_helper'
require 'socket'
require 'timeout'
require 'websocket'

# Real TLS handshakes against a local server whose certificate is signed by the trusted fixture CA,
# for a name that does or does not match the host the client dials.
RSpec.describe MockServer::WebSocketClient, 'TLS hostname verification' do
  fixtures = File.expand_path('../../../test-fixtures/tls', __dir__)
  ca_cert_path = File.join(fixtures, 'ca.pem')

  def mint_server_certificate(fixtures, san)
    ca_cert = OpenSSL::X509::Certificate.new(File.read(File.join(fixtures, 'ca.pem')))
    ca_key = OpenSSL::PKey.read(File.read(File.join(fixtures, 'ca-key-pkcs8.pem')))
    key = OpenSSL::PKey::EC.generate('prime256v1')
    cert = OpenSSL::X509::Certificate.new
    cert.version = 2
    cert.serial = rand(1 << 64)
    cert.subject = OpenSSL::X509::Name.parse('/CN=websocket-tls-spec')
    cert.issuer = ca_cert.subject
    cert.public_key = key
    cert.not_before = Time.now - 60
    cert.not_after = Time.now + 3600
    extensions = OpenSSL::X509::ExtensionFactory.new(ca_cert, cert)
    cert.add_extension(extensions.create_extension('subjectAltName', san))
    cert.add_extension(extensions.create_extension('extendedKeyUsage', 'serverAuth'))
    cert.sign(ca_key, OpenSSL::Digest.new('SHA256'))
    [cert, key]
  end

  # Accepts one connection; on a completed TLS handshake it records the upgrade request and
  # registers the client as MockServer would.
  def start_server(cert, key)
    context = OpenSSL::SSL::SSLContext.new
    context.cert = cert
    context.key = key
    tcp = TCPServer.new('127.0.0.1', 0)
    server = OpenSSL::SSL::SSLServer.new(tcp, context)
    received = Queue.new
    thread = Thread.new do
      socket = server.accept
      handshake = WebSocket::Handshake::Server.new
      handshake << socket.readpartial(4096) until handshake.finished?
      received << handshake.headers
      socket.write(handshake.to_s)
      registration = MockServer.build_ws_message(MockServer::TYPE_CLIENT_ID_DTO, 'clientId' => 'tls-spec-client')
      socket.write(WebSocket::Frame::Outgoing::Server.new(version: handshake.version, data: registration, type: :text).to_s)
      sleep 0.5
      socket.close
    rescue OpenSSL::SSL::SSLError, IOError, SystemCallError
      nil
    end
    [tcp.addr[1], received, thread, tcp]
  end

  it 'refuses a certificate from the trusted CA issued for another name, before sending any header' do
    cert, key = mint_server_certificate(fixtures, 'DNS:wrong.example')
    port, received, thread, tcp = start_server(cert, key)
    client = described_class.new

    expect do
      client.connect('127.0.0.1', port, secure: true, ca_cert_path: ca_cert_path, authorization: 'Basic c2VjcmV0')
    end.to raise_error(OpenSSL::SSL::SSLError, /hostname/)
    thread.join(5)
    expect(received).to be_empty
  ensure
    client&.close
    tcp&.close
  end

  it 'accepts a certificate from the trusted CA issued for the host it dials' do
    cert, key = mint_server_certificate(fixtures, 'IP:127.0.0.1')
    port, received, thread, tcp = start_server(cert, key)
    client = described_class.new

    client_id = client.connect('127.0.0.1', port, secure: true, ca_cert_path: ca_cert_path,
                                                  authorization: 'Basic c2VjcmV0')

    expect(client_id).to eq('tls-spec-client')
    expect(Timeout.timeout(5) { received.pop }['authorization']).to eq('Basic c2VjcmV0')
  ensure
    client&.close
    thread&.join(5)
    tcp&.close
  end

  it 'does not check the name when tls_verify is false' do
    cert, key = mint_server_certificate(fixtures, 'DNS:wrong.example')
    port, _received, thread, tcp = start_server(cert, key)
    client = described_class.new

    expect(client.connect('127.0.0.1', port, secure: true, tls_verify: false)).to eq('tls-spec-client')
  ensure
    client&.close
    thread&.join(5)
    tcp&.close
  end
end
