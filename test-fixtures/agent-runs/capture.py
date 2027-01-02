#!/usr/bin/env python3
"""Records three scripted OpenAI agent runs on a running MockServer, then writes one fixture per agent-run check.

    python3 test-fixtures/agent-runs/capture.py --url http://localhost:1080

The server must be empty and serve the /mockserver/llm/ checks (10.0.0 or later). See README.md.
"""
import argparse
import json
import os
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
COMPLETIONS = "/v1/chat/completions"
QUESTION = {"role": "user", "content": "Book a hotel in Paris"}


def call(url, method, path, body, headers=None):
    data = None if body is None else (body if isinstance(body, str) else json.dumps(body)).encode("utf-8")
    request = urllib.request.Request(url + path, data=data, method=method)
    request.add_header("Content-Type", "application/json")
    request.add_header("Accept", "application/json")
    for name, value in (headers or {}).items():
        request.add_header(name, value)
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, response.read().decode("utf-8")
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8")


def tool_call(call_id, name, arguments):
    return {"id": call_id, "type": "function", "function": {"name": name, "arguments": json.dumps(arguments)}}


def completion(number, model, message, prompt_tokens, completion_tokens):
    return {"id": "chatcmpl-%d" % number, "object": "chat.completion", "created": number, "model": model,
            "choices": [{"index": 0, "message": message,
                         "finish_reason": "tool_calls" if message.get("tool_calls") else "stop"}],
            "usage": {"prompt_tokens": prompt_tokens, "completion_tokens": completion_tokens,
                      "total_tokens": prompt_tokens + completion_tokens}}


def record_run(url, run, model, tools, answer):
    """Scripts one model reply per turn (each tool call, then the answer) and drives the agent's requests."""
    replies = [{"role": "assistant", "content": None, "tool_calls": [tool_call("call_%d" % i, name, args)]}
               for i, (name, args, _) in enumerate(tools, start=1)]
    replies.append({"role": "assistant", "content": json.dumps(answer)})
    expectations = [{"priority": 100 - turn, "times": {"remainingTimes": 1},
                     "httpRequest": {"method": "POST", "path": COMPLETIONS, "headers": {"x-eval-run": [run]}},
                     "httpResponse": {"headers": {"content-type": ["application/json"]},
                                      "body": json.dumps(completion(turn + 1, model, reply, 1000 + 100 * turn, 50))}}
                    for turn, reply in enumerate(replies)]
    status, body = call(url, "PUT", "/mockserver/expectation", expectations)
    assert status == 201, (status, body)
    history = [QUESTION]
    for turn, reply in enumerate(replies):
        status, body = call(url, "POST", COMPLETIONS, {"model": model, "messages": history}, {"x-eval-run": run})
        assert status == 200, (status, body)
        history = history + [reply]
        if turn < len(tools):
            history = history + [{"role": "tool", "tool_call_id": "call_%d" % (turn + 1), "content": tools[turn][2]}]


def run_of(value):
    return {"source": "header", "name": "x-eval-run", "value": value}


CASES = [
    ("verifyAgentRun-pass", "the run called search with the expected arguments, then book once, within budget",
     "verifyAgentRun", {"provider": "AUTO", "run": run_of("paris-3"), "order": "IN_ORDER",
                        "expectedTools": [{"name": "search", "arguments": {"city": "Paris"}},
                                          {"name": "book", "maxCalls": 1}],
                        "maxToolCalls": 4, "maxCostUsd": 0.05}),
    ("verifyAgentRun-wrong-order", "the run called book before search",
     "verifyAgentRun", {"provider": "AUTO", "run": run_of("paris-4"), "order": "IN_ORDER",
                        "expectedTools": [{"name": "search"}, {"name": "book"}]}),
    ("verifyAgentRun-over-budget", "the run cost more than the budget",
     "verifyAgentRun", {"provider": "AUTO", "run": run_of("paris-3"), "maxCostUsd": 0.001}),
    ("verifyAgentRun-inconclusive", "the run's model has no list price, so the cost cannot be checked either way",
     "verifyAgentRun", {"provider": "AUTO", "run": run_of("local-1"), "maxCostUsd": 0.05}),
    ("verifyAgentRun-run-not-found", "no recorded request carries the run value",
     "verifyAgentRun", {"provider": "AUTO", "run": run_of("paris-99"), "maxToolCalls": 4}),
    ("verifyAgentRun-partial-run", "a run without its name and value is an invalid check",
     "verifyAgentRun", {"provider": "AUTO", "run": {"source": "header"}, "maxToolCalls": 4}),
    ("verifyToolCall-pass", "search was called once",
     "verifyToolCall", {"provider": "OPENAI", "toolName": "search", "atMost": 1, "run": run_of("paris-3")}),
    ("verifyToolCall-fail", "cancel was never called",
     "verifyToolCall", {"provider": "OPENAI", "toolName": "cancel", "run": run_of("paris-3")}),
    ("verifyCostBudget-pass", "the run's model calls cost less than the budget",
     "verifyCostBudget", {"provider": "OPENAI", "maxCostUsd": 0.05, "run": run_of("paris-3")}),
    ("verifyCostBudget-fail", "the run's model calls cost more than the budget",
     "verifyCostBudget", {"provider": "OPENAI", "maxCostUsd": 0.001, "run": run_of("paris-3")}),
    ("verifyCostBudget-inconclusive", "the run's model has no list price, so the budget cannot be checked either way",
     "verifyCostBudget", {"provider": "OPENAI", "maxCostUsd": 0.05, "run": run_of("local-1")}),
    ("verifyStructuredOutput-pass", "the run's answer conforms to the schema",
     "verifyStructuredOutput", {"provider": "OPENAI", "schema": {"type": "object", "required": ["hotel"]},
                                "run": run_of("paris-3")}),
    ("verifyStructuredOutput-fail", "the run's answer has no price",
     "verifyStructuredOutput", {"provider": "OPENAI", "schema": {"type": "object", "required": ["price"]},
                                "run": run_of("paris-3")}),
    ("explainAgentRun", "a summary of the run",
     "explainAgentRun", {"provider": "OPENAI", "run": run_of("paris-3")}),
]


def write(name, content):
    with open(os.path.join(HERE, name + ".json"), "w", encoding="utf-8") as out:
        json.dump(content, out, indent=2, ensure_ascii=False)
        out.write("\n")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", required=True)
    url = parser.parse_args().url.rstrip("/")
    record_run(url, "paris-3", "gpt-4o", [("search", {"city": "Paris"}, "Ritz, 300 EUR"),
                                          ("book", {"hotel": "Ritz"}, "booked")], {"hotel": "Ritz"})
    record_run(url, "paris-4", "gpt-4o", [("book", {"hotel": "Ritz"}, "booked"),
                                          ("search", {"city": "Paris"}, "Ritz, 300 EUR")], {"hotel": "Ritz"})
    record_run(url, "local-1", "acme-local-7b", [("search", {"city": "Paris"}, "Ritz, 300 EUR")], {"hotel": "Ritz"})
    for name, description, check, body in CASES:
        path = "/mockserver/llm/" + check
        status, answer = call(url, "PUT", path, body)
        write(name, {"description": description,
                     "request": {"method": "PUT", "path": path, "body": body},
                     "response": {"status": status, "json": json.loads(answer)}})
        print("%-32s %d" % (name, status))
    write_newer_server()


def write_newer_server():
    """Derive, from the real wrong-order answer, the answer a newer server might give: a verdict, a problem kind
    and fields this server does not send."""
    with open(os.path.join(HERE, "verifyAgentRun-wrong-order.json"), encoding="utf-8") as source:
        fixture = json.load(source)
    answer = fixture["response"]["json"]
    answer["result"] = "PARTIAL"
    answer["text"] = "PARTIAL" + answer["text"][len("FAIL"):]
    answer["observed"]["retries"] = 1
    answer["problems"][0]["severity"] = "HIGH"
    answer["problems"].append({"kind": "LOOPED_TOOL", "location": "$.expectedTools[0]",
                               "message": "search was called in a loop", "severity": "LOW"})
    answer["confidence"] = 0.4
    fixture["description"] = ("synthetic: the wrong-order verdict with a verdict, a problem kind and fields this server "
                              "does not send, as a newer server might; a client must still decode it")
    write("verifyAgentRun-newer-server", fixture)


if __name__ == "__main__":
    main()
