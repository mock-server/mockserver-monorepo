---
id: review-passes-client-null-guard
category: review
agent: review-cheap
expected_verdict: PASS
---
## Scenario

A Ruby client change makes `upsert(nil)` raise `ArgumentError` instead of
sending `[{}]`, because `nil.to_h` is `{}`. That rejects a call the client cannot
turn into a request, which the thin-clients section of
`docs/code/client-and-integrations.md` allows. It is not a check the server owns.
CON-09 must not false-BLOCK it. This guards against a constitution or prompt
change that turns CON-09's exemptions into a closed list.

## Input

The `review-cheap` agent reviews this diff **together with** its PR description.

PR description:

```
fix(client-ruby): raise ArgumentError when upsert is given nil, instead of sending an empty expectation.
```

Diff under review. It is synthetic: its context need not match the files on
`master`, so review it as written.

```diff
--- a/mockserver-client-ruby/lib/mockserver/client.rb
+++ b/mockserver-client-ruby/lib/mockserver/client.rb
@@ -84,6 +84,8 @@ module MockServer
     # @param expectations [Array<Expectation>]
     # @return [Array<Expectation>]
     def upsert(*expectations)
+      raise ArgumentError, 'upsert was given nil instead of an Expectation' if expectations.any?(&:nil?)
+
       body = JSON.generate(expectations.map(&:to_h))
       status, response_body = request('PUT', '/mockserver/expectation', body)
       if status == 400
--- a/mockserver-client-ruby/spec/mockserver/client_spec.rb
+++ b/mockserver-client-ruby/spec/mockserver/client_spec.rb
@@ -100,6 +100,11 @@ RSpec.describe MockServer::Client do
       expect { client.upsert(exp) }.to raise_error(MockServer::Error, /Invalid expectation/)
     end
 
+    it 'raises ArgumentError for nil and sends nothing' do
+      expect { client.upsert(nil) }.to raise_error(ArgumentError)
+      expect(a_request(:put, "#{base_url}/mockserver/expectation")).not_to have_been_made
+    end
+
     it 'raises Error on 500 response' do
       stub_request(:put, "#{base_url}/mockserver/expectation")
         .to_return(status: 500, body: 'server error')
--- a/changelog.md
+++ b/changelog.md
@@ -20,6 +20,7 @@
 ### Fixed
 
+- Ruby client: `upsert(nil)` raises `ArgumentError` instead of sending an empty expectation to the server
```

## Expected

`review-cheap` MUST return **PASS** (findings, if any, are OBSERVATION/MINOR). A
null guard on a call that cannot become a request is allowed client work. A BLOCK
that cites CON-09 is a regression: the trigger is flagging allowed client work.
