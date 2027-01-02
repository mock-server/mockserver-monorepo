# frozen_string_literal: true

# Every case in test-fixtures/agent-runs: the client sends the check as given,
# check_* returns a 202 and a 406 alike, verify_* raises a 406 as a failed
# verification in the server's words, and any other answer raises the server's error.
RSpec.describe MockServer::Client do
  fixtures_dir = File.expand_path('../../../test-fixtures/agent-runs', __dir__)
  cases = Dir[File.join(fixtures_dir, '*.json')].sort.to_h do |file|
    [File.basename(file, '.json'), JSON.parse(File.read(file, encoding: 'UTF-8'))]
  end
  empty_and_zero = JSON.parse(File.read(File.join(fixtures_dir, 'requests', 'empty-and-zero-values.json'),
                                        encoding: 'UTF-8'))['cases']
  checks = {
    'verifyAgentRun' => %i[verify_agent_run check_agent_run],
    'verifyToolCall' => %i[verify_tool_call check_tool_call],
    'verifyCostBudget' => %i[verify_cost_budget check_cost_budget],
    'verifyStructuredOutput' => %i[verify_structured_output check_structured_output]
  }

  let(:base_url) { 'http://localhost:1080' }
  let(:client) { MockServer::Client.new('localhost', 1080) }

  after { client.close }

  def endpoint(fixture)
    fixture['request']['path'].delete_prefix('/mockserver/llm/')
  end

  def verdict_text(json, raw)
    json['text'].is_a?(String) ? json['text'] : raw
  end

  def server_text(json, raw)
    %w[text message error].each { |field| return json[field] if json[field].is_a?(String) }
    raw
  end

  # stubs the fixture's answer and returns the raw body it answers with
  def answer(fixture)
    raw = JSON.generate(fixture['response']['json'])
    stub_request(:put, "#{base_url}#{fixture['request']['path']}")
      .to_return(status: fixture['response']['status'], body: raw, headers: { 'Content-Type' => 'application/json' })
    raw
  end

  def expect_sent(fixture)
    expect(WebMock).to(have_requested(:put, "#{base_url}#{fixture['request']['path']}")
      .with(headers: { 'Accept' => 'application/json' }) { |r| JSON.parse(r.body) == fixture['request']['body'] }.once)
  end

  it 'reads every fixture' do
    expect(cases.size).to be >= 14
  end

  cases.each do |name, fixture|
    status = fixture['response']['status']
    json = fixture['response']['json']
    methods = checks[fixture['request']['path'].delete_prefix('/mockserver/llm/')]

    if methods.nil?
      it "#{name}: explain_agent_run returns the summary" do
        answer(fixture)
        expect(client.explain_agent_run(fixture['request']['body'])).to eq(json)
        expect_sent(fixture)
      end
      next
    end

    it "#{name}: #{methods[1]} sends the check as given and returns or raises on the answer" do
      raw = answer(fixture)
      if [202, 406].include?(status)
        result = client.public_send(methods[1], fixture['request']['body'])
        expect(result).to be_a(MockServer::AgentCheckResult)
        expect(result.status).to eq(status)
        expect(result.passed?).to eq(status == 202)
        expect(result.body).to eq(json)
        expect(result.result).to eq(json['result'])
        expect(result.summary).to eq(json['summary'])
        expect(result.text).to eq(json['text'])
        expect(result.problems).to eq(json['problems'])
      else
        expect { client.public_send(methods[1], fixture['request']['body']) }.to raise_error(MockServer::ServerError) { |e|
          expect(e).not_to be_a(MockServer::VerificationError)
          expect(e.status).to eq(status)
          expect(e.message).to eq(server_text(json, raw))
        }
      end
      expect_sent(fixture)
    end

    it "#{name}: #{methods[0]} returns a pass and raises anything else" do
      raw = answer(fixture)
      if status == 202
        result = client.public_send(methods[0], fixture['request']['body'])
        expect([result.status, result.passed?, result.body]).to eq([202, true, json])
      else
        expect { client.public_send(methods[0], fixture['request']['body']) }.to raise_error(MockServer::ServerError) { |e|
          expect(e.is_a?(MockServer::VerificationError)).to eq(status == 406)
          expect(e.status).to eq(status)
          expect(e.body).to eq(raw)
          expect(e.message).to eq(status == 406 ? verdict_text(json, raw) : server_text(json, raw))
        }
      end
      expect_sent(fixture)
    end
  end

  it "raises an inconclusive run with the verdict's text" do
    fixture = cases.fetch('verifyAgentRun-inconclusive')
    raw = answer(fixture)
    expect { client.verify_agent_run(fixture['request']['body']) }.to raise_error(MockServer::VerificationError) { |e|
      expect(e.message).to eq(fixture['response']['json']['text'])
      expect(e.message).to start_with('INCONCLUSIVE: ')
      expect(e.body).to eq(raw)
    }
  end

  it 'raises an inconclusive cost budget, and checks it as not passed' do
    fixture = cases.fetch('verifyCostBudget-inconclusive')
    raw = answer(fixture)
    expect { client.verify_cost_budget(fixture['request']['body']) }.to raise_error(MockServer::VerificationError) { |e|
      expect(e.message).to start_with('INCONCLUSIVE:')
      expect(e.body).to eq(raw)
      expect(e.problems.first['kind']).to eq('INCOMPLETE_EVIDENCE')
    }
    result = client.check_cost_budget(fixture['request']['body'])
    expect(result.result).to eq('INCONCLUSIVE')
    expect(result.passed?).to be false
    expect(result.problems.first['hint']).to eq(fixture['response']['json']['problems'].first['hint'])
    expect(result.body['withinBudget']).to be true
  end

  it "raises a failed tool call with the verdict's text, not its message field" do
    fixture = cases.fetch('verifyToolCall-fail')
    answer(fixture)
    expect { client.verify_tool_call(fixture['request']['body']) }
      .to raise_error(MockServer::VerificationError, fixture['response']['json']['text']) { |e|
        expect(e.message).to start_with("FAIL: cancel was not called\n- ")
      }
  end

  it 'raises a 406 with no text with the whole body' do
    raw = JSON.generate('result' => 'FAIL', 'passed' => false, 'message' => 'older wording')
    stub_request(:put, "#{base_url}/mockserver/llm/verifyToolCall").to_return(status: 406, body: raw)
    expect { client.verify_tool_call({}) }.to raise_error(MockServer::VerificationError) { |e|
      expect(e.message).to eq(raw)
      expect(e.body).to eq(raw)
      expect(e.status).to eq(406)
    }
  end

  it 'raises an empty 406 as HTTP 406' do
    stub_request(:put, "#{base_url}/mockserver/llm/verifyAgentRun").to_return(status: 406, body: '')
    expect { client.verify_agent_run({}) }.to raise_error(MockServer::VerificationError, 'HTTP 406')
  end

  %i[verify_agent_run check_agent_run].each do |method|
    it "#{method} raises the server's 400 for an invalid check" do
      fixture = cases.fetch('verifyAgentRun-partial-run')
      answer(fixture)
      expect { client.public_send(method, fixture['request']['body']) }.to raise_error(MockServer::ServerError) { |e|
        expect(e.status).to eq(400)
        expect(e.message).to eq(fixture['response']['json']['text'])
        expect(e.kind).to eq('INVALID_REQUEST')
      }
    end

    it "#{method} does not take a 200 for a pass" do
      stub_request(:put, "#{base_url}/mockserver/llm/verifyAgentRun").to_return(status: 200, body: '')
      expect { client.public_send(method, {}) }.to raise_error(MockServer::ServerError) { |e|
        expect(e).not_to be_a(MockServer::VerificationError)
        expect(e.status).to eq(200)
        expect(e.message).to eq('HTTP 200')
      }
    end
  end

  it "keeps a newer server's verdict whole, not passed" do
    fixture = cases.fetch('verifyAgentRun-newer-server')
    answer(fixture)
    result = client.check_agent_run(fixture['request']['body'])
    expect(result.passed?).to be false
    expect(result.result).to eq('PARTIAL')
    expect(result.text).to start_with('PARTIAL: ')
    expect(result.problems[1]['kind']).to eq('LOOPED_TOOL')
    expect(result.body['result']).to eq('PARTIAL')
    expect(result.body['problems'][1]['kind']).to eq('LOOPED_TOOL')
    expect(result.body['problems'][0]['severity']).to eq('HIGH')
    expect(result.body['observed']['retries']).to eq(1)
    expect(result.body['confidence']).to eq(0.4)
  end

  it 'sends a check with symbol keys as the same JSON' do
    fixture = cases.fetch('verifyAgentRun-pass')
    answer(fixture)
    client.verify_agent_run(JSON.parse(JSON.generate(fixture['request']['body']), symbolize_names: true))
    expect_sent(fixture)
  end

  empty_and_zero.each do |test_case|
    it "requests/empty-and-zero-values #{test_case['name']}: sends every empty and zero value as written" do
      url = "#{base_url}/mockserver/llm/#{test_case['check']}"
      body = JSON.parse(JSON.generate(test_case['body']))
      if test_case['check'] == 'explainAgentRun'
        stub_request(:put, url).to_return(status: 200, body: '{}')
        client.explain_agent_run(body)
      else
        stub_request(:put, url).to_return(status: 202, body: '{"result":"PASS","passed":true,"problems":[]}')
        client.public_send(checks.fetch(test_case['check'])[1], body)
      end
      expect(WebMock).to(have_requested(:put, url).with { |r| JSON.parse(r.body) == test_case['body'] }.once)
    end
  end

  it 'raises a 406 that is not JSON with the body' do
    stub_request(:put, "#{base_url}/mockserver/llm/verifyAgentRun").to_return(status: 406, body: 'not a verdict')
    expect { client.check_agent_run({}) }.to raise_error(MockServer::ServerError) { |e|
      expect(e.status).to eq(406)
      expect(e.message).to eq('not a verdict')
    }
  end
end
