"""A tiny tool-using agent. This is the code under test.

It asks an OpenAI-style chat completions API what to do, calls tools on an
MCP server when the model asks for them, and returns the model's final answer.
It uses only the Python standard library, so the example needs no LLM SDK.
"""

import json
import socket
import urllib.request


class Agent:
    def __init__(self, llm_url, mcp_url, headers=None, llm_headers=None, tool_timeout=2.0,
                 tool_retries=0, max_steps=5):
        self.llm_url = llm_url
        self.mcp_url = mcp_url
        self.headers = dict(headers or {})  # sent to the model and the tools
        self.llm_headers = dict(llm_headers or {})  # sent to the model only, e.g. an API key
        self.tool_timeout = tool_timeout  # None means wait for ever
        self.tool_retries = tool_retries
        self.max_steps = max_steps
        self._rpc_id = 0

    def ask(self, question):
        self._mcp("initialize", {"protocolVersion": "2025-03-26", "capabilities": {},
                                 "clientInfo": {"name": "example-agent", "version": "1.0"}})
        tools = self._mcp("tools/list", {})["tools"]
        messages = [
            {"role": "system", "content": "You answer weather questions using tools."},
            {"role": "user", "content": question},
        ]
        for _ in range(self.max_steps):
            reply = self._post(self.llm_url, {
                "model": "gpt-4o-mini",
                "messages": messages,
                "tools": [{"type": "function", "function": {
                    "name": t["name"],
                    "description": t.get("description", ""),
                    "parameters": t.get("inputSchema", {"type": "object"}),
                }} for t in tools],
            }, timeout=60, extra_headers=self.llm_headers)
            message = reply["choices"][0]["message"]
            if not message.get("tool_calls"):
                return message.get("content") or ""
            messages.append(message)
            for call in message["tool_calls"]:
                name = call["function"]["name"]
                arguments = json.loads(call["function"]["arguments"] or "{}")
                messages.append({"role": "tool", "tool_call_id": call["id"],
                                 "content": self._call_tool(name, arguments)})
        return "I could not finish within the step limit."

    def _call_tool(self, name, arguments):
        # A tool failure becomes a tool result the model can read, never an exception.
        error = None
        for _ in range(1 + self.tool_retries):
            try:
                result = self._mcp("tools/call", {"name": name, "arguments": arguments},
                                   timeout=self.tool_timeout)
            except (TimeoutError, socket.timeout):
                error = f"ERROR: tool {name} timed out"
                continue
            except (OSError, KeyError, ValueError) as e:
                error = f"ERROR: tool {name} failed: {e}"
                continue
            text = " ".join(c.get("text", "") for c in result.get("content", []))
            if not result.get("isError"):
                return text
            error = f"ERROR: tool {name} returned an error: {text}"
        return error

    def _mcp(self, method, params, timeout=10):
        self._rpc_id += 1
        reply = self._post(self.mcp_url, {"jsonrpc": "2.0", "id": self._rpc_id,
                                          "method": method, "params": params}, timeout)
        if "error" in reply:
            raise ValueError(reply["error"].get("message", "JSON-RPC error"))
        return reply["result"]

    def _post(self, url, body, timeout, extra_headers=None):
        request = urllib.request.Request(
            url, data=json.dumps(body).encode(), method="POST",
            headers={"Content-Type": "application/json",
                     "Accept": "application/json, text/event-stream",
                     **self.headers, **(extra_headers or {})})
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return json.loads(response.read())
