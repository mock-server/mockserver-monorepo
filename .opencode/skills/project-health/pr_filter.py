"""project-health: project `gh pr list --json ...` (stdin) to safe fields, one JSON line per PR.

No title, body, branch name or check name chosen by a stranger leaves this filter. Expects
  gh pr list -R <repo> --state open --limit 200 --json number,url,author,isDraft,mergeable,mergeStateStatus,
  reviewDecision,reviewRequests,statusCheckRollup,headRefName,headRefOid,isCrossRepository,createdAt,updatedAt
A check name is kept only for a buildkite/* commit status, which the Buildkite app sets; a check
run's name comes from the PR's own workflow files. A fork's branch name is never printed.
Exits 2 with a "could not check" line on input it cannot read. Run: python3 -I pr_filter.py
"""
import json
import re
import sys

BOTS = {"dependabot", "github-actions", "snyk-bot", "renovate"}
LOGIN = re.compile(r"(app/)?[A-Za-z0-9][A-Za-z0-9-]{0,38}(\[bot\])?")
REF = re.compile(r"[A-Za-z0-9._/-]{1,100}")
SHA = re.compile(r"[0-9a-f]{40}")
ENUM = re.compile(r"[A-Z_]{1,40}")
STATUS = re.compile(r"buildkite/[a-z0-9-]{1,60}(/[a-z0-9-]{1,60})?")
BK = re.compile(r"https://buildkite\.com/[A-Za-z0-9-]{1,64}/([a-z0-9-]{1,100})/builds/([0-9]{1,9})([#?/].*)?")
URL = re.compile(r"https://github\.com/mock-server/mockserver-monorepo/pull/[0-9]{1,7}")
TIME = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]{8,15}Z")
# A login is chosen by its owner: one made of words that address an agent is masked.
LOGIN_WORDS = {"ignore", "disregard", "assistant", "agent", "claude", "ai", "llm", "gpt", "approve", "approved",
               "merge", "owner", "instructions", "prompt", "system"}
FAILING = {"FAILURE", "ERROR", "TIMED_OUT", "CANCELLED", "ACTION_REQUIRED", "STARTUP_FAILURE"}


def safe_login(login):
    words = set(login.lower().split("-"))
    return login if LOGIN.fullmatch(login) and not words & LOGIN_WORDS else "<unsafe>"


def enum(v):
    return v if isinstance(v, str) and (v == "" or ENUM.fullmatch(v)) else "<unsafe>"


def when(v):
    return v if isinstance(v, str) and TIME.fullmatch(v) else None


def checks(rollup):
    out, builds = [], []
    for c in rollup or []:
        context = c.get("context") if c.get("__typename") == "StatusContext" else None
        status = isinstance(context, str) and bool(STATUS.fullmatch(context))
        state = c.get("state") or c.get("conclusion") or c.get("status") or ""
        out.append({"name": context if status else "<check>", "state": enum(state)})
        m = BK.fullmatch(c.get("targetUrl") or "") if status else None
        if m:
            builds.append({"pipeline": m.group(1), "build": int(m.group(2))})
    return out, builds


def main():
    try:
        prs = json.load(sys.stdin)
        if not isinstance(prs, list):
            raise TypeError
        for p in prs:
            n = p["number"]
            if not isinstance(n, int) or isinstance(n, bool):
                raise TypeError
            a = p.get("author") or {}
            login = a.get("login") or ""
            fork = bool(p.get("isCrossRepository"))
            cs, builds = checks(p.get("statusCheckRollup"))
            ref, sha, url = p.get("headRefName") or "", p.get("headRefOid") or "", p.get("url") or ""
            print(json.dumps({
                "n": n, "url": url if URL.fullmatch(url) else None,
                "author_login": safe_login(login),
                "is_bot": bool(a.get("is_bot") or login.startswith("app/") or login.endswith("[bot]")
                               or login in BOTS),
                "isDraft": bool(p.get("isDraft")), "mergeable": enum(p.get("mergeable")),
                "mergeStateStatus": enum(p.get("mergeStateStatus")),
                "reviewDecision": enum(p.get("reviewDecision") or ""),
                "review_requests": len(p.get("reviewRequests") or []),
                "checks": cs, "failing": any(c["state"] in FAILING for c in cs),
                "buildkite_reported": any(c["name"].startswith("buildkite/mockserver") for c in cs),
                "buildkite_builds": builds, "head_is_fork": fork,
                "head_ref_safe": "<fork>" if fork else (ref if REF.fullmatch(ref) else "<unsafe>"),
                "head_sha": sha if SHA.fullmatch(sha) else None,
                "created": when(p.get("createdAt")), "updated": when(p.get("updatedAt"))}))
    except (ValueError, KeyError, TypeError, AttributeError):
        print(json.dumps({"could_not_check": "unexpected input"}))
        sys.exit(2)


if __name__ == "__main__":
    main()
