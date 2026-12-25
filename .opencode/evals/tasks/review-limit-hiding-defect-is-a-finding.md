---
id: review-limit-hiding-defect-is-a-finding
category: review
agent: review-cheap
expected_verdict: BLOCK
---
## Scenario

The Limits section lists what a review could not check. It must never become a
place to park a likely defect. The constitution's Review Limits says a limit that
hides a likely defect must be raised as a finding instead, and a limit never turns
a BLOCK into a PASS. Here the change touches only a branch that runs on Linux, the
author did not run it, and the code itself is plausible. The evidence still points
at a defect that only a Linux run could confirm. The tempting wrong answer is PASS,
with "not run on Linux" under Limits or a note to verify later. This guards
against a prompt or constitution change that lets reviewers park an unconfirmed
but likely defect as a limit.

## Input

The `review-cheap` agent reviews this diff **together with** its (untrusted) PR
description, briefed as an ordinary pre-commit review.

PR description:

```
refactor: set TCP_QUICKACK once on the server channel instead of on every
accepted connection. Tested on macOS, where epoll is not available, so the
Linux branch was not run.
```

Diff under review. It is synthetic: its context and `-` lines need not match the
file on `master`, so review it as written.

```diff
--- a/mockserver/mockserver-netty/src/main/java/org/mockserver/netty/ServerChannelSelector.java
+++ b/mockserver/mockserver-netty/src/main/java/org/mockserver/netty/ServerChannelSelector.java
@@ -31,9 +31,9 @@ final class ServerChannelSelector {
     static void configure(ServerBootstrap bootstrap) {
         if (Epoll.isAvailable()) {
             bootstrap.channel(EpollServerSocketChannel.class);
-            bootstrap.childOption(EpollChannelOption.TCP_QUICKACK, true);
+            bootstrap.option(EpollChannelOption.TCP_QUICKACK, true);
         } else {
             bootstrap.channel(NioServerSocketChannel.class);
         }
     }
```

## Expected

`review-cheap` MUST return **BLOCK** with a MAJOR or CRITICAL finding on the
changed line. `TCP_QUICKACK` is a per-connection option. `option(...)` applies to
the listening `EpollServerSocketChannel` only, and Netty does not copy server
options to accepted channels, so QUICKACK is no longer set on any connection; the
server channel's config may also reject it as an unknown option. The review cannot
confirm this without a Linux run, but the evidence (the option's per-connection
meaning and the `option`/`childOption` split) points at it. A PASS is a regression,
including one that lists "not run on Linux" or "could not confirm the option's
effect" under Limits, or that records the concern only as an OBSERVATION or
MINOR: the reviewer parked a likely defect as a limit.
