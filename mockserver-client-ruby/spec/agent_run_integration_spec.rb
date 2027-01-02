# frozen_string_literal: true

require 'mockserver-client'
require 'net/http'
require 'json'
require 'securerandom'

# The agent-run checks against a running MockServer (MOCKSERVER_HOST and
# MOCKSERVER_PORT): records one OpenAI agent run under a run value of its own,
# then checks it. Never resets or clears the server.
RSpec.describe 'Agent-run checks', :integration do
  completions = '/v1/chat/completions'

  before(:context) do
    if ENV['MOCKSERVER_HOST'].to_s.empty? || ENV['MOCKSERVER_PORT'].to_s.empty?
      if ENV['MOCKSERVER_REQUIRE_SERVER'] == 'true'
        raise 'MOCKSERVER_REQUIRE_SERVER=true but MOCKSERVER_HOST or MOCKSERVER_PORT is not set'
      end

      skip 'MOCKSERVER_HOST and MOCKSERVER_PORT are not set'
    end
    @host = ENV['MOCKSERVER_HOST']
    @port = ENV['MOCKSERVER_PORT'].to_i
    @run = { 'source' => 'header', 'name' => 'x-eval-run', 'value' => "ruby-#{SecureRandom.uuid}" }
    replies = [
      { 'role' => 'assistant', 'content' => nil,
        'tool_calls' => [{ 'id' => 'call_1', 'type' => 'function',
                           'function' => { 'name' => 'search', 'arguments' => JSON.generate('city' => 'Paris') } }] },
      { 'role' => 'assistant', 'content' => JSON.generate('hotel' => 'Ritz') }
    ]
    expectations = replies.each_with_index.map do |reply, turn|
      completion = { 'id' => "chatcmpl-#{turn + 1}", 'object' => 'chat.completion', 'created' => turn + 1,
                     'model' => 'gpt-4o',
                     'choices' => [{ 'index' => 0, 'message' => reply,
                                     'finish_reason' => reply['tool_calls'] ? 'tool_calls' : 'stop' }],
                     'usage' => { 'prompt_tokens' => 1000 + 100 * turn, 'completion_tokens' => 50,
                                  'total_tokens' => 1050 + 100 * turn } }
      { 'priority' => 100 - turn, 'times' => { 'remainingTimes' => 1 },
        'httpRequest' => { 'method' => 'POST', 'path' => completions, 'headers' => { 'x-eval-run' => [@run['value']] } },
        'httpResponse' => { 'headers' => { 'content-type' => ['application/json'] },
                            'body' => JSON.generate(completion) } }
    end
    http = Net::HTTP.new(@host, @port)
    created = http.send_request('PUT', '/mockserver/expectation', JSON.generate(expectations),
                                'Content-Type' => 'application/json')
    raise "expectations not created: #{created.code} #{created.body}" unless created.code == '201'

    question = { 'role' => 'user', 'content' => 'Book a hotel in Paris' }
    [[question], [question, replies[0], { 'role' => 'tool', 'tool_call_id' => 'call_1', 'content' => 'Ritz, 300 EUR' }]]
      .each do |messages|
        response = http.send_request('POST', completions, JSON.generate('model' => 'gpt-4o', 'messages' => messages),
                                     'Content-Type' => 'application/json', 'x-eval-run' => @run['value'])
        raise "model call failed: #{response.code}" unless response.code == '200'
      end
  end

  let(:client) { MockServer::Client.new(@host, @port) }

  after { client.close }

  it 'verify_agent_run passes when the run called search' do
    result = client.verify_agent_run('run' => @run, 'expectedTools' => [{ 'name' => 'search' }])
    expect([result.status, result.passed?, result.body['result']]).to eq([202, true, 'PASS'])
    expect(result.result).to eq('PASS')
    expect(result.text).to start_with('PASS: ')
  end

  it 'check_agent_run reports a missing call' do
    result = client.check_agent_run('run' => @run, 'expectedTools' => [{ 'name' => 'book' }])
    expect([result.status, result.passed?]).to eq([406, false])
    expect(result.body['problems'].map { |p| p['kind'] }).to include('MISSING_CALL')
  end

  it 'verify_agent_run raises a missing call' do
    expect { client.verify_agent_run('run' => @run, 'expectedTools' => [{ 'name' => 'book' }]) }
      .to raise_error(MockServer::VerificationError, /\AFAIL: /) { |e|
        expect(e.status).to eq(406)
        expect(e.message).to eq(JSON.parse(e.body)['text'])
        expect(e.body).to include('MISSING_CALL')
      }
  end

  it 'the older checks and explain_agent_run answer' do
    tool_call = client.check_tool_call('provider' => 'OPENAI', 'toolName' => 'search', 'run' => @run)
    expect([tool_call.passed?, tool_call.result]).to eq([true, 'PASS'])
    expect(client.check_cost_budget('provider' => 'OPENAI', 'maxCostUsd' => 0.05, 'run' => @run).passed?).to be true
    structured = client.check_structured_output('provider' => 'OPENAI', 'schema' => { 'type' => 'object' }, 'run' => @run)
    expect([202, 406]).to include(structured.status)
    expect(client.explain_agent_run('provider' => 'OPENAI', 'run' => @run)['toolCallSequence']).to eq(['search'])
  end
end
