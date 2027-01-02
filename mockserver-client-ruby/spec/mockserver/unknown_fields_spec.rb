# frozen_string_literal: true

require 'json'

# A key a model does not know is kept by from_hash and sent back, as written, by to_h, so the
# server (not the client) can refuse a mistyped field and name it with a "did you mean" hint.
RSpec.describe MockServer::UnknownFields do
  describe 'a top-level typo' do
    it 'is sent as written' do
      expect(MockServer::HttpRequest.from_hash({ 'paht' => '/x' }).to_h).to eq({ 'paht' => '/x' })
    end

    it 'leaves the known field beside it as before' do
      request = MockServer::HttpRequest.from_hash({ 'method' => 'GET', 'paht' => '/x' })
      expect(request.method).to eq('GET')
      expect(request.path).to be_nil
      expect(request.to_h).to eq({ 'method' => 'GET', 'paht' => '/x' })
    end

    it 'is kept on an expectation written with symbol keys' do
      expectation = MockServer::Expectation.from_hash({ httpRequest: { path: '/x' }, tiems: { remainingTimes: 1 } })
      expect(expectation.to_h['tiems']).to eq({ 'remainingTimes' => 1 })
      expect(expectation.to_h['httpRequest']).to eq({ 'path' => '/x' })
    end
  end

  describe 'a nested typo' do
    it 'reaches the wire at every level' do
      expectation = MockServer::Expectation.from_hash({
        'httpRequest' => { 'paht' => '/x', 'method' => 'GET' },
        'httpResponse' => { 'statusCode' => 201, 'bdoy' => 'hello' },
        'times' => { 'remainingTimes' => 2, 'unlimted' => false }
      })
      wire = expectation.to_h
      expect(wire['httpRequest']).to eq({ 'method' => 'GET', 'paht' => '/x' })
      expect(wire['httpResponse']).to eq({ 'statusCode' => 201, 'bdoy' => 'hello' })
      expect(wire['times']).to eq({ 'remainingTimes' => 2, 'unlimted' => false })
    end

    it 'is kept in a typed body' do
      request = MockServer::HttpRequest.from_hash({ 'body' => { 'type' => 'STRING', 'string' => 'a', 'sbuString' => true } })
      expect(request.body).to be_a(MockServer::Body)
      expect(request.to_h['body']).to eq({ 'type' => 'STRING', 'string' => 'a', 'sbuString' => true })
    end

    it 'is kept in a JSON-RPC body' do
      request = MockServer::HttpRequest.from_hash({ 'body' => { 'type' => 'JSON_RPC', 'method' => 'm', 'paramSchema' => '{}' } })
      expect(request.body).to be_a(MockServer::JsonRpcBody)
      expect(request.to_h['body']).to eq({ 'type' => 'JSON_RPC', 'method' => 'm', 'paramSchema' => '{}' })
    end

    it 'keeps a body with a mistyped type key as the hash written' do
      request = MockServer::HttpRequest.from_hash({ 'body' => { 'tpye' => 'STRING', 'string' => 'a' } })
      expect(request.to_h['body']).to eq({ 'tpye' => 'STRING', 'string' => 'a' })
    end

    it 'is kept in a verification' do
      verification = MockServer::Verification.from_hash({ 'httpRequest' => { 'paht' => '/x' },
                                                          'times' => { 'atLeast' => 1, 'atMots' => 2 } })
      expect(verification.to_h['httpRequest']).to eq({ 'paht' => '/x' })
      expect(verification.to_h['times']['atMots']).to eq(2)
    end

    it 'is kept in a frozen model and survives a with_ call' do
      matcher = MockServer::DateTimeMatcher.from_hash({ 'before' => 'now', 'zoen' => 'UTC' })
      expect(matcher).to be_frozen
      expect(matcher.to_h).to eq({ 'before' => 'now', 'zoen' => 'UTC' })
      expect(matcher.with_zone('Z').to_h).to eq({ 'before' => 'now', 'zone' => 'Z', 'zoen' => 'UTC' })
    end

    it 'survives dup' do
      request = MockServer::HttpRequest.from_hash({ 'paht' => '/x' })
      expect(request.dup.to_h).to eq({ 'paht' => '/x' })
    end
  end

  describe 'no duplicate and no override' do
    it 'puts the unknown key on the wire once' do
      text = JSON.generate(MockServer::Expectation.from_hash({ 'httpRequest' => { 'paht' => '/x' } }).to_h)
      expect(text.scan('"paht"').length).to eq(1)
    end

    it 'never replaces a key the model writes' do
      namespace = Module.new
      namespace.const_set(:Model, Class.new do
        attr_reader :a

        def initialize(a)
          @a = a
        end

        def to_h
          { 'a' => @a, 'b' => 'from the model' }
        end

        def self.from_hash(data)
          new(data['a'])
        end
      end)
      described_class.preserve(namespace)
      model = namespace::Model.from_hash({ 'a' => 1, 'b' => 'as written', 'c' => 3 })
      expect(model.to_h).to eq({ 'a' => 1, 'b' => 'from the model', 'c' => 3 })
    end

    it 'sends a changed known field with its new value' do
      request = MockServer::HttpRequest.from_hash({ 'path' => '/x', 'paht' => '/y' })
      request.path = '/z'
      expect(request.to_h).to eq({ 'path' => '/z', 'paht' => '/y' })
    end
  end

  describe 'never invents a field' do
    def model_reading(&read)
      namespace = Module.new
      namespace.const_set(:Model, Class.new do
        define_singleton_method(:from_hash) { |data| new.tap { read.call(data) } }
        define_method(:to_h) { {} }
      end)
      described_class.preserve(namespace)
      namespace::Model
    end

    {
      'each' => ->(d) { d.each { |_k, _v| nil } },
      'map' => ->(d) { d.map { |k, _v| k } },
      'keys' => ->(d) { d.keys },
      'to_a' => ->(d) { d.to_a },
      'dup' => ->(d) { d.dup },
      'reject' => ->(d) { d.reject { |k, _v| k == 'x' } },
      'select' => ->(d) { d.select { |k, _v| k == 'x' } },
      'merge' => ->(d) { d.merge({}) },
      'to_json' => ->(d) { d.to_json },
      'inspect' => ->(d) { d.inspect },
      '==' => ->(d) { d == {} },
      'any?' => ->(d) { d.any? { |k, _v| k == 'x' } },
      'each_with_object' => ->(d) { d.each_with_object({}) { |(k, v), h| h[k] = v } },
      'transform_values' => ->(d) { d.transform_values(&:to_s) }
    }.each do |name, read|
      it "counts #{name} as reading every key" do
        model = model_reading(&read).from_hash({ 'x' => 1, 'y' => 2 })
        expect(described_class.unknown_fields(model)).to eq({})
        expect(model.to_h).to eq({})
      end
    end

    it 'counts key? as reading that key only' do
      model = model_reading { |d| d.key?('x') }.from_hash({ 'x' => 1, 'y' => 2 })
      expect(described_class.unknown_fields(model)).to eq({ 'y' => 2 })
    end

    it 'keeps nothing for a well-formed hash' do
      data = {
        'httpRequest' => { 'method' => 'GET', 'path' => '/x' },
        'httpResponse' => { 'statusCode' => 200, 'body' => 'ok' },
        'times' => { 'remainingTimes' => 1 }
      }
      expectation = MockServer::Expectation.from_hash(data)
      expect(described_class.unknown_fields(expectation)).to eq({})
      expect(described_class.unknown_fields(expectation.http_request)).to eq({})
      expect(expectation.to_h['httpRequest']).to eq(data['httpRequest'])
    end

    it 'does not change the caller hash' do
      data = { 'paht' => '/x', 'method' => 'GET' }
      MockServer::HttpRequest.from_hash(data).to_h
      expect(data).to eq({ 'paht' => '/x', 'method' => 'GET' })
    end
  end

  describe 'a model the server returned' do
    let(:base_url) { 'http://localhost:1080' }

    it 'sends a field the client does not know back on re-upsert' do
      retrieved = [{ 'id' => 'one', 'httpRequest' => { 'path' => '/x', 'newMatcher' => { 'k' => 1 } },
                     'httpResponse' => { 'statusCode' => 200 }, 'futureAction' => true }]
      stub_request(:put, "#{base_url}/mockserver/retrieve?type=ACTIVE_EXPECTATIONS&format=JSON")
        .to_return(status: 200, body: JSON.generate(retrieved))
      sent = nil
      stub_request(:put, "#{base_url}/mockserver/expectation")
        .with { |request| sent = JSON.parse(request.body) }
        .to_return(status: 201, body: '[]')
      client = MockServer::Client.new('localhost', 1080)
      client.upsert(*client.retrieve_active_expectations)
      client.close
      expect(sent[0]['httpRequest']).to eq({ 'path' => '/x', 'newMatcher' => { 'k' => 1 } })
      expect(sent[0]['futureAction']).to be(true)
      expect(sent[0]['id']).to eq('one')
    end

    it 'round-trips a load check field such as valid' do
      scenario = MockServer::LoadScenario.from_hash({
        'name' => 's',
        'steps' => [{ 'request' => { 'path' => '/' },
                      'checks' => [{ 'source' => 'STATUS', 'comparator' => 'EQ', 'value' => '200', 'valid' => true }] }]
      })
      expect(scenario.to_h['steps'][0]['checks'][0]['valid']).to be(true)
    end
  end
end
