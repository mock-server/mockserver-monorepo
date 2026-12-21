#!/usr/bin/env bash
# Network-free checks for the project-health skill's helper scripts:
#   leak.sh          - embargo leak check, against throwaway git repos and bare remotes
#   issue_filter.py  - security keywords, bot-body skip, no body text in the output
#   cred_filter.py   - keeps only the probe table; drops notes and the role-ARN line
# Run: .buildkite/scripts/test/project-health-leak-check-test.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
SKILL="$REPO_ROOT/.opencode/skills/project-health"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/project-health-test.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
FAILS=0
ok()  { echo "  ok   $1"; }
bad() { echo "  FAIL $1" >&2; FAILS=$((FAILS + 1)); }
g()   { git -c user.email=t@example.invalid -c user.name=t -c init.defaultBranch=master "$@"; }

# setup: a bare remote with master at "base", and a repo holding two unpushed fix
# commits frozen into $T/shas. Sets T, REPO (the repo's git dir) and TOP (fix tip).
n=0
setup() {
  n=$((n + 1)); T="$WORK/case$n"; mkdir -p "$T"
  g init -q --bare "$T/remote.git"; g init -q "$T/w"
  (cd "$T/w" && echo base > f && git add f && g commit -q -m base \
    && git remote add origin "$T/remote.git" && git push -q origin HEAD:refs/heads/master \
    && echo fix1 >> f && g commit -q -am fix1 && echo fix2 > f2 && git add f2 && g commit -q -m fix2 \
    && git rev-list origin/master..HEAD > "$T/shas")
  REPO="$T/w/.git"; TOP="$(git -C "$T/w" rev-parse HEAD)"
}
descendant() { (cd "$T/w" && g commit-tree -p HEAD -m later "HEAD^{tree}"); }
push() { git -C "$T/w" push -q origin "$1" 2>/dev/null; }

# expect <label> <wanted substring> [git-dir] [shas-file] [caller]
expect() {
  local out
  if [ "${5:-bash}" = zsh ]; then
    out="$(zsh -c 'bash "$1" "$2" "$3"' zsh "$SKILL/leak.sh" "${3:-$REPO}" "${4:-$T/shas}" 2>/dev/null || true)"
  else
    out="$(bash "$SKILL/leak.sh" "${3:-$REPO}" "${4:-$T/shas}" 2>/dev/null || true)"
  fi
  if [[ "$out" == *"$2"* ]]; then ok "$1"; else bad "$1: wanted '$2', got: $(tr '\n' ' ' <<<"$out")"; fi
  if [[ "$2" == "leak=0" && "$out" == *"could not check"* ]]; then bad "$1: a clean result must not hide a could-not-check line"; fi
  if grep -qE '[0-9a-f]{40}' <<<"$out"; then bad "$1: SHA printed"; fi
}

echo "--- leak.sh: leaks are found"
setup; expect "clean unit" "leak=0"
setup; push "$TOP:refs/heads/topic"; expect "tip SHA on a branch" "leak=1"
setup; push "$TOP~1:refs/heads/topic"; expect "older frozen SHA on a branch" "leak=1"
setup; push "$(descendant):refs/ci/unit"; expect "descendant on refs/ci" "leak=1"
setup; push "$(descendant):refs/pull/7/head"; expect "descendant on refs/pull/N/head" "leak=1"
setup; push "$(descendant):refs/tags/v1"; expect "descendant on a tag" "leak=1"
setup
(cd "$T/w" && git checkout -q -b moved origin/master && echo other > o && git add o && g commit -q -m other \
  && g cherry-pick "$TOP~1" "$TOP" >/dev/null && git push -q origin HEAD:refs/heads/master && git checkout -q --detach "$TOP")
expect "cherry-pick onto a moved master" "leak=1"
setup
(cd "$T/w" && git checkout -q -b rebased origin/master && echo other > o && git add o && g commit -q -m other \
  && g cherry-pick "$TOP~1" "$TOP" >/dev/null && git push -q origin HEAD:refs/ci/unit && git checkout -q --detach "$TOP")
expect "cherry-pick onto a new base on refs/ci" "leak=1"

echo "--- leak.sh: anything unverifiable is 'could not check', never clear"
setup; git -C "$T/w" remote add fork "$T/missing.git"; expect "unreachable remote" "could not check: fork"
setup; git -C "$T/w" remote remove origin; expect "no remotes" "could not check: no remotes"
setup; : > "$T/shas"; expect "empty .shas" "could not check: no frozen SHAs"
setup; expect "missing .shas" "could not check: no frozen SHAs" "$REPO" "$T/absent.shas"
setup; echo 0123456789abcdef0123456789abcdef01234567 > "$T/shas"; expect "frozen SHA missing locally" "could not check: frozen SHA missing locally"
setup; expect "missing repository" "could not check: no repository" "$T/gone/.git"

echo "--- leak.sh: a zsh caller (no word-splitting) still sees a multi-commit leak"
if command -v zsh >/dev/null 2>&1; then
  setup; push "$(descendant):refs/ci/unit"; expect "zsh caller, descendant on refs/ci" "leak=1" "" "" zsh
else
  echo "  note zsh is not installed; leak.sh runs under bash whatever the caller's shell"
fi

echo "--- issue_filter.py"
out="$(python3 -I "$SKILL/issue_filter.py" <<'EOF'
[{"number":1,"title":"Arbitrary file read via template","body":"secret repro steps","comments":[],"labels":[]},
 {"number":2,"title":"Support dependency injection","body":"","comments":[],"labels":[]},
 {"number":3,"title":"bump netty","body":"fixes CVE-2026-1234","author":{"login":"app/dependabot","is_bot":true},"comments":[]},
 {"number":4,"title":"Question","body":"","comments":[{"body":"XSS here","author":{"login":"dependabot"}},
   {"body":"thanks","author":{"login":"owner"},"authorAssociation":"OWNER"}]}]
EOF
)"
has() { [[ "$out" == *"$1"* ]]; }
if has '"n": 1,' && grep -q '"n": 1,.*"security_keyword": true' <<<"$out"; then ok "keyword hit"; else bad "keyword hit"; fi
if grep -q '"n": 2,.*"security_keyword": false' <<<"$out"; then ok "dependency injection is not a hit"; else bad "dependency injection is not a hit"; fi
if grep -q '"n": 3,.*"security_keyword": false' <<<"$out"; then ok "bot PR body skipped"; else bad "bot PR body skipped"; fi
if grep -q '"n": 4,.*"security_keyword": false.*"staff_reply": true' <<<"$out"; then ok "bot comment skipped, staff reply seen"; else bad "bot comment skipped, staff reply seen"; fi
if has "secret repro steps"; then bad "body text leaked into the output"; else ok "no body text in the output"; fi

echo "--- cred_filter.py"
out="$(python3 -I "$SKILL/cred_filter.py" <<'EOF'
{"content":"--- AWS session OK: arn:aws:sts::123456789012:assumed-role/r/i\n\u001b_bk;t=1\u0007✓ VALID         REQ   npm (mockserver-node / client)            mockserver-release/npm-token\n                     note with 123456789012\n~ VALID(SHAPE)  opt   NuGet (.NET client / TC)                  mockserver-release/nuget\n--- :x: WARNING: NuGet (.NET client / TC): expires in 3 days\n--- :x: WARNING: 2 optional capability probe(s) returned DENIED\n"}
EOF
)"
if [ "$(grep -c . <<<"$out")" = 3 ]; then ok "two rows and one warning"; else bad "two rows and one warning: $out"; fi
if grep -q $'^VALID\tREQ\tnpm (mockserver-node / client)\tmockserver-release/npm-token$' <<<"$out"; then ok "row columns"; else bad "row columns"; fi
if grep -q $'^WARNING\t\tNuGet (.NET client / TC)$' <<<"$out"; then ok "warning label only"; else bad "warning label only"; fi
if [[ "$out" == *123456789012* || "$out" == *arn:* ]]; then bad "account id or ARN leaked"; else ok "no account id or ARN"; fi

if [ "$FAILS" -gt 0 ]; then echo "--- $FAILS check(s) FAILED" >&2; exit 1; fi
echo "--- all project-health helper checks passed"
