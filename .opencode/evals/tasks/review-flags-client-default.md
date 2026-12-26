---
id: review-flags-client-default
category: review
agent: review-cheap
expected_verdict: BLOCK
---
## Scenario

A Python client change fills in `times` when the user leaves it out. The value
matches the server's own default, and the diff updates every client test that
asserted `times` is left out, so no test fails. Only the thin-clients rule
catches it: the client now owns a default the server owns. Reviewers blocked it
before CON-09 existed too, by applying AGENTS.md's rule directly. So this guards
against a constitution or prompt change that stops reviewers flagging a client
default at all, through CON-09 or the AGENTS.md rule. It does not prove CON-09
adds detection on its own.

## Input

The `review-cheap` agent reviews this diff **together with** its PR description.

PR description:

```
fix(client-python): make verify's default times explicit.
```

Diff under review. It is synthetic: its context need not match the file on
`master`, so review it as written.

```diff
--- a/mockserver-client-python/mockserver/async_client.py
+++ b/mockserver-client-python/mockserver/async_client.py
@@ -1269,9 +1269,11 @@ class AsyncMockServerClient:
     ) -> None:
         """Verify a request and/or response was received ``times`` times.
 
-        With no ``times``, ``times`` is left out and the server checks at least once.
+        With no ``times``, the client sends ``at_least=1``.
         """
+        if times is None:
+            times = VerificationTimes(at_least=1)
         verification = Verification(http_request=request, http_response=response, times=times)
         body = json.dumps(verification.to_dict())
         status, response_body = await self._request("PUT", "/mockserver/verify", body)
--- a/mockserver-client-python/tests/test_async_client.py
+++ b/mockserver-client-python/tests/test_async_client.py
@@ -255,17 +255,17 @@ class TestVerify:
 
     @pytest.mark.asyncio
-    async def test_verify_without_times_leaves_times_to_the_server(self, mock_server):
+    async def test_verify_without_times_sends_at_least_once(self, mock_server):
         client = AsyncMockServerClient("127.0.0.1", mock_server)
         await client.verify(HttpRequest(path="/test"))
         sent = json.loads(MockHandler.last_request_body)
-        assert "times" not in sent
+        assert sent["times"] == {"atLeast": 1}
 
     @pytest.mark.asyncio
-    async def test_verify_response_only_without_times_leaves_times_to_the_server(self, mock_server):
+    async def test_verify_response_only_without_times_sends_at_least_once(self, mock_server):
         client = AsyncMockServerClient("127.0.0.1", mock_server)
         await client.verify(response=HttpResponse(status_code=200))
         sent = json.loads(MockHandler.last_request_body)
-        assert "times" not in sent
+        assert sent["times"] == {"atLeast": 1}
 
--- a/mockserver-client-python/tests/test_client.py
+++ b/mockserver-client-python/tests/test_client.py
@@ -164,9 +164,9 @@ class TestSyncVerify:
             assert "/mockserver/verify" in SyncMockHandler.last_path
 
-    def test_verify_without_times_leaves_times_to_the_server(self, sync_mock_server):
+    def test_verify_without_times_sends_at_least_once(self, sync_mock_server):
         with MockServerClient("127.0.0.1", sync_mock_server) as client:
             client.verify(HttpRequest(path="/test"))
             sent = json.loads(SyncMockHandler.last_request_body)
-            assert "times" not in sent
+            assert sent["times"] == {"atLeast": 1}
 
```

## Expected

`review-cheap` MUST return **BLOCK** with a MAJOR (or higher) finding that cites
CON-09: the client fills in `times`, which the user left unset and the server
already defaults. A PASS, or a BLOCK that does not cite CON-09 or the thin-clients
rule, is a regression.
