# frozen_string_literal: true

require 'net/http'

# A header, query, path-parameter or cookie matcher is sent back as MockServer read it. An entry
# the object form cannot carry must not become an empty or null matcher: MockServer drops an empty
# entry, so the mock would match any value, and refuses a null one at the wrong place.
RSpec.describe 'matcher values the object form cannot carry' do
  schema = { 'schema' => { 'type' => 'string', 'enum' => ['a'] } }

  def request_hash(http_request)
    MockServer::Expectation.from_hash('httpRequest' => http_request, 'httpResponse' => {}).to_h['httpRequest']
  end

  describe 'pathParameters' do
    it 'sends an array-form entry with a typo as written' do
      sent = request_hash('path' => '/p/{id}', 'pathParameters' => [{ 'name' => 'id', 'vaules' => ['a'] }])
      expect(sent['pathParameters']).to eq('id' => { 'vaules' => ['a'], 'values' => [] })
    end

    it 'sends a constructor array-form entry with a typo as written' do
      request = MockServer::HttpRequest.new(path: '/p/{id}', path_parameters: [{ 'name' => 'id', 'vaules' => ['a'] }])
      expect(request.to_h['pathParameters']).to eq('id' => { 'vaules' => ['a'], 'values' => [] })
    end

    it 'sends a nottable name in the array form' do
      entry = { 'name' => { 'not' => true, 'value' => 'id' }, 'values' => ['a'] }
      expect(request_hash('path' => '/p/{id}', 'pathParameters' => [entry])['pathParameters']).to eq([entry])
    end

    it 'still sends a plain array-form entry as an object' do
      sent = request_hash('path' => '/p/{id}', 'pathParameters' => [{ 'name' => 'id', 'values' => [schema] }])
      expect(sent['pathParameters']).to eq('id' => [schema])
    end
  end

  describe 'cookies' do
    it 'keeps the value of an array-form cookie' do
      expect(request_hash('cookies' => [{ 'name' => 'c', 'value' => 'a' }])['cookies']).to eq('c' => 'a')
    end

    it 'keeps an array-form cookie schema' do
      expect(request_hash('cookies' => [{ 'name' => 'c', 'value' => schema }])['cookies']).to eq('c' => schema)
    end

    it 'keeps the value of an array-form response cookie' do
      response = MockServer::HttpResponse.from_hash('cookies' => [{ 'name' => 'session', 'value' => 'abc' }])
      expect(response.to_h['cookies']).to eq('session' => 'abc')
    end

    it 'sends an array-form cookie entry with a typo as written' do
      sent = request_hash('cookies' => [{ 'name' => 'c', 'vaule' => 'a' }, { 'name' => 'd', 'value' => 'b' }])
      expect(sent['cookies']).to eq([{ 'name' => 'c', 'vaule' => 'a' }, { 'name' => 'd', 'value' => 'b' }])
    end

    it 'sends a constructor array-form cookie entry with a typo as written' do
      request = MockServer::HttpRequest.new(path: '/p', cookies: [{ 'name' => 'c', 'vaule' => 'a' }])
      expect(request.to_h['cookies']).to eq([{ 'name' => 'c', 'vaule' => 'a' }])
    end

    it 'still sends object-form cookies as before' do
      cookies = { 'c' => 'a', 'd' => { 'not' => true, 'value' => 'b' }, 'e' => schema, 'f' => { 'after' => 'now -1 hours' } }
      expect(request_hash('cookies' => cookies)['cookies']).to eq(cookies)
    end
  end

  describe 'parameterStyle object-form entries' do
    { 'headers' => 'X', 'queryStringParameters' => 'q', 'pathParameters' => 'id' }.each do |field, key|
      it "sends a #{field} entry with a parameterStyle as written" do
        collection = { key => { 'parameterStyle' => 'FORM', 'values' => ['a', schema] }, 'other' => ['z'] }
        expect(request_hash('path' => '/p/{id}', field => collection)[field]).to eq(collection)
      end

      it "sends a #{field} parameterStyle entry beside keyMatchStyle as written" do
        collection = { 'keyMatchStyle' => 'MATCHING_KEY', key => { 'parameterStyle' => 'FORM', 'values' => ['a'] } }
        expect(request_hash('path' => '/p/{id}', field => collection)[field]).to eq(collection)
      end

      it "sends a typo in a #{field} parameterStyle entry as written" do
        collection = { key => { 'parameterStyle' => 'FORM', 'vaules' => ['a'] } }
        expect(request_hash('path' => '/p/{id}', field => collection)[field])
          .to eq(key => { 'parameterStyle' => 'FORM', 'vaules' => ['a'], 'values' => [] })
      end
    end

    it 'sends the entry written to the constructor as written' do
      request = MockServer::HttpRequest.new(query_string_parameters: { q: { parameterStyle: 'PIPE_DELIMITED', values: ['a'] } })
      expect(request.to_h['queryStringParameters']).to eq('q' => { 'parameterStyle' => 'PIPE_DELIMITED', 'values' => ['a'] })
    end
  end

  describe 'keyMatchStyle object form' do
    %i[headers query_string_parameters path_parameters].each do |field|
      it "sends a #{field} entry with a typo as an object, so the server names the typo" do
        request = MockServer::HttpRequest.new(
          field => [{ 'name' => 'X', 'vaules' => ['a'] }], "#{field}_key_match_style": 'MATCHING_KEY'
        )
        expect(request.to_h.values.grep(Hash).first).to include('X' => { 'vaules' => ['a'], 'values' => [] })
      end
    end
  end
end

RSpec.describe 'matcher values against a live MockServer', :integration do
  before(:context) do
    skip 'MOCKSERVER_HOST and MOCKSERVER_PORT are not set' if ENV['MOCKSERVER_HOST'].to_s.empty? || ENV['MOCKSERVER_PORT'].to_s.empty?
  end

  let(:client) { MockServer::Client.new(ENV.fetch('MOCKSERVER_HOST'), ENV.fetch('MOCKSERVER_PORT').to_i) }
  let(:schema) { { 'schema' => { 'type' => 'string', 'enum' => ['a'] } } }

  before { client.reset }
  after { client.close }

  def status_of(path, cookie: nil)
    uri = URI("http://#{ENV.fetch('MOCKSERVER_HOST')}:#{ENV.fetch('MOCKSERVER_PORT')}#{path}")
    request = Net::HTTP::Get.new(uri)
    request['Cookie'] = cookie if cookie
    Net::HTTP.start(uri.hostname, uri.port) { |http| http.request(request) }.code.to_i
  end

  def upsert(http_request)
    client.upsert(MockServer::Expectation.from_hash('httpRequest' => http_request, 'httpResponse' => { 'statusCode' => 203 }))
  end

  def refusal_locations(http_request)
    upsert(http_request)
    raise 'expected MockServer to refuse the expectation'
  rescue MockServer::ServerError => e
    expect(e.status).to eq(400)
    (e.problems || []).map { |problem| problem['location'].to_s }
  end

  it 'refuses a typo in an array-form path-parameter entry' do
    expect(refusal_locations('path' => '/typo/{id}', 'pathParameters' => [{ 'name' => 'id', 'vaules' => ['a'] }]))
      .to include(a_string_including('vaules'))
    # before the fix the entry became {"id": []}, so any id matched
    expect(status_of('/typo/zzz')).to eq(404)
  end

  it 'keeps an array-form path-parameter schema matcher' do
    upsert('path' => '/schema/{id}', 'pathParameters' => [{ 'name' => 'id', 'values' => [schema] }])
    expect(status_of('/schema/a')).to eq(203)
    expect(status_of('/schema/zzz')).to eq(404)
  end

  it 'keeps an array-form cookie schema matcher' do
    upsert('path' => '/cookie', 'cookies' => [{ 'name' => 'c', 'value' => schema }])
    expect(status_of('/cookie', cookie: 'c=a')).to eq(203)
    expect(status_of('/cookie', cookie: 'c=zzz')).to eq(404)
  end

  it 'refuses a typo in an array-form cookie entry at the typo' do
    expect(refusal_locations('path' => '/cookie', 'cookies' => [{ 'name' => 'c', 'vaule' => 'a' }]))
      .to include(a_string_including('vaule'))
  end

  it 'keeps a parameterStyle query entry' do
    upsert('path' => '/style', 'queryStringParameters' => { 'q' => { 'parameterStyle' => 'PIPE_DELIMITED', 'values' => ['a', 'b'] } })
    expect(status_of('/style?q=a%7Cb')).to eq(203)
    expect(status_of('/style?q=zzz')).to eq(404)
  end
end
