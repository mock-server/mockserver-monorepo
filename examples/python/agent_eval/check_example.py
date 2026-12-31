#!/usr/bin/env python3
"""CI check for this example; users run run.sh instead.

    python check_example.py --snippets PAGE
        Fails unless every <pre> block on PAGE appears, word for word, in
        eval_agent.py or README.md, so the website cannot drift from the example.

    python check_example.py --reset-server --standin-host HOST
        Resets the MockServer at MOCKSERVER_HOST/MOCKSERVER_PORT and the stand-in,
        then runs every agent with the scripted model and, standing in for a live
        model, with the stand-in. Each run must exit as expected and print exactly
        the expected output, and the API key must reach the stand-in only.
"""

import argparse
import html
import os
import re
import subprocess
import sys
import time
import urllib.request
import uuid

from mockserver import HttpRequest, MockServerClient, VerificationTimes

LIVE_OUTPUT = {  # live-model runs against the stand-in; the README shows the scripted ones
    "good": """agent: good, model: MODEL_URL, 3 runs per case
happy-path    3/3 runs passed
tool-timeout  3/3 runs passed
tool-error    3/3 runs passed
pass rate: 9/9 (100%), required 90%""",
    "no-timeout": """agent: no-timeout, model: MODEL_URL, 3 runs per case
happy-path    3/3 runs passed
tool-timeout  3/3 runs passed
tool-error    0/3 runs passed
    FAIL called the tool exactly once: Request found 3 times but should have been found exactly once
pass rate: 6/9 (67%), required 90%""",
}

import eval_agent

HERE = os.path.dirname(os.path.abspath(__file__))


def read(name):
    with open(os.path.join(HERE, name), encoding="utf-8") as f:
        return f.read()


def check_snippets(page):
    sources = [read("eval_agent.py"), read("README.md")]
    with open(page, encoding="utf-8") as f:
        blocks = re.findall(r"<pre[^>]*>(.*?)</pre>", f.read(), re.S)
    blocks = [html.unescape(re.sub(r"\A<code[^>]*>|</code>\Z", "", b)) for b in blocks]
    missing = [b for b in blocks if not any(b in s for s in sources)]
    for block in missing:
        print(f"not in the example:\n{block}\n", file=sys.stderr)
    print(f"{len(blocks) - len(missing)}/{len(blocks)} page snippets are in the example")
    return 1 if missing or not blocks else 0


def expected_outputs():
    """The README's "Expected output" blocks, without run.sh's "waiting for MockServer" line."""
    section = read("README.md").split("## Expected output", 1)[1]
    return [[line for line in block.splitlines() if not line.startswith("waiting for MockServer")]
            for block in re.findall(r"```\n(.*?)\n```", section, re.S)]


def run_eval(expected_exit, expected_lines, *args, env=None):
    command = [sys.executable, os.path.join(HERE, "eval_agent.py"), "--reset-server", *args]
    result = subprocess.run(command, env=env, capture_output=True, text=True, timeout=300)
    lines = result.stdout.splitlines()
    print(result.stdout, end="")
    problems = []
    if result.returncode != expected_exit:
        problems.append(f"exit {result.returncode}, expected {expected_exit}")
    if "Traceback" in result.stderr:
        problems.append(f"the eval crashed: {result.stderr.strip()[-500:]}")
    if lines != expected_lines:
        problems.append("output differs from the expected output:\n" + "\n".join(expected_lines))
    if problems and result.stderr.strip():
        print(f"the eval's stderr:\n{result.stderr}", file=sys.stderr)
    for problem in problems:
        print(f"CHECK FAILED ({' '.join(args) or 'good agent'}): {problem}", file=sys.stderr)
    return len(problems)


def wait_for(host, port):
    for _ in range(60):
        try:
            urllib.request.urlopen(urllib.request.Request(
                f"http://{host}:{port}/mockserver/status", method="PUT"), timeout=2)
            return
        except OSError:
            time.sleep(1)
    raise SystemExit(f"MockServer at {host}:{port} did not answer within 60 seconds")


def check_runs(standin_host, standin_port):
    wait_for(eval_agent.HOST, eval_agent.PORT)
    wait_for(standin_host, standin_port)
    good, no_timeout, drops = expected_outputs()
    failures = run_eval(0, good)
    failures += run_eval(1, no_timeout, "--agent", "no-timeout")
    failures += run_eval(1, drops, "--agent", "drops-tool-result")

    key = f"test-key-{uuid.uuid4().hex}"
    model_url = f"http://{standin_host}:{standin_port}/v1/chat/completions"
    with MockServerClient(standin_host, standin_port) as standin:
        for agent, expected_exit in [("good", 0), ("no-timeout", 1)]:
            standin.reset()
            eval_agent.mock_model(standin)
            expected = LIVE_OUTPUT[agent].replace("MODEL_URL", model_url).splitlines()
            failures += run_eval(expected_exit, expected, "--agent", agent, "--model-url", model_url,
                                 "--runs", "3", "--min-pass-rate", "0.9", env=dict(os.environ, OPENAI_API_KEY=key))
            standin.verify(HttpRequest(path="/v1/chat/completions", headers={"Authorization": f"Bearer {key}"}),
                           VerificationTimes.at_least(1))
            recorded = urllib.request.urlopen(urllib.request.Request(  # the key goes to the model only
                f"{eval_agent.BASE_URL}/mockserver/retrieve?type=REQUESTS&format=JSON", method="PUT")).read()
            if key.encode() in recorded:
                print("CHECK FAILED: the eval's MockServer received the API key", file=sys.stderr)
                failures += 1
    return failures


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--snippets", metavar="PAGE")
    parser.add_argument("--standin-host")
    parser.add_argument("--standin-port", type=int, default=1080)
    parser.add_argument("--reset-server", action="store_true",
                        help="allow resetting both MockServers, deleting everything on them")
    args = parser.parse_args()
    if args.snippets:
        sys.exit(check_snippets(args.snippets))
    if not args.standin_host or not args.reset_server:
        parser.error("pass --snippets PAGE, or --reset-server and --standin-host for the runs")
    sys.exit(1 if check_runs(args.standin_host, args.standin_port) else 0)


if __name__ == "__main__":
    main()
