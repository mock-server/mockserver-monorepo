#!/usr/bin/env bash
# Tests components/docker-legacy-latest.sh (moves jamesdbloom/mockserver:latest to the
# mockserver/mockserver:latest digest) against stub docker, aws and sleep commands, and
# the Docker Hub legacy push probe in check-release-credentials.sh against a stub curl.
# No network, credentials or Docker.
#
#   ./scripts/release/test-docker-legacy-latest.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source-path=SCRIPTDIR source=_lib.sh
source "$SCRIPT_DIR/_lib.sh"
COMPONENT="$SCRIPT_DIR/components/docker-legacy-latest.sh"
CRED="$SCRIPT_DIR/check-release-credentials.sh"

mkdir -p "$REPO_ROOT/.tmp"
WORK="$(mktemp -d "$REPO_ROOT/.tmp/docker-legacy-latest.XXXXXX")"
completed=false
# A parse error can end the script with status 0 under bash 3.2 (macOS), so a run that
# stops before the last line fails here.
cleanup() {
  local rc=$?
  rm -rf "${WORK:?}"
  if [[ "$completed" != true && "$rc" -eq 0 ]]; then
    echo "stopped before the end" >&2
    rc=1
  fi
  exit "$rc"
}
trap cleanup EXIT

failures=0
pass() { echo "  ok   $*"; }
fail() { echo "  FAIL $*" >&2; failures=$((failures + 1)); }
expect_eq() { # description expected actual
  if [[ "$2" == "$3" ]]; then pass "$1"; else fail "$1: expected '$2', got '$3'"; fi
}

DIGEST_RELEASE="sha256:$(printf '%064d' 0 | tr 0 a)"
DIGEST_OLD="sha256:$(printf '%064d' 0 | tr 0 b)"
DIGEST_OTHER="sha256:$(printf '%064d' 0 | tr 0 c)"
LEGACY="jamesdbloom/mockserver:latest"
STATE="$WORK/state"
mkdir -p "$WORK/bin"

# Registry state is one file per tag under $STATE/tags; every call is logged to $STATE/calls.
# deny-push and corrupt in $STATE make the copy fail or land a different digest.
cat > "$WORK/bin/docker" <<'STUB'
#!/usr/bin/env bash
tagfile() { printf '%s/tags/%s' "$STUB_STATE" "$(printf '%s' "$1" | tr '/:@' '___')"; }
echo "docker $*" >> "$STUB_STATE/calls"
case "$1 ${2:-} ${3:-}" in
  "login "*)
    cat > /dev/null
    [[ ! -e "$STUB_STATE/login-fails" ]] ;;
  "buildx imagetools inspect")
    f="$(tagfile "$4")"
    [[ -f "$f" ]] || { echo "ERROR: $4: not found" >&2; exit 1; }
    printf 'Name:      docker.io/%s\nMediaType: application/vnd.oci.image.index.v1+json\nDigest:    %s\n\nManifests:\n' "$4" "$(cat "$f")" ;;
  "buildx imagetools create")
    [[ "$4" == "--tag" && $# -eq 6 ]] || { echo "unexpected create arguments: $*" >&2; exit 2; }
    [[ -e "$STUB_STATE/deny-push" ]] && { echo "ERROR: failed to push $5: insufficient_scope: authorization failed" >&2; exit 1; }
    d="${6#*@}"
    [[ -e "$STUB_STATE/corrupt" ]] && d="$DIGEST_OTHER"
    printf '%s' "$d" > "$(tagfile "$5")" ;;
  *) echo "unexpected docker call: $*" >&2; exit 99 ;;
esac
STUB
cat > "$WORK/bin/aws" <<'STUB'
#!/usr/bin/env bash
echo "aws $*" >> "$STUB_STATE/calls"
printf '{"username":"stub-user","token":"stub-token"}\n'
STUB
printf '#!/usr/bin/env bash\nexit 0\n' > "$WORK/bin/sleep"
chmod +x "$WORK/bin/docker" "$WORK/bin/aws" "$WORK/bin/sleep"

set_tag() { printf '%s' "$2" > "$STATE/tags/$(printf '%s' "$1" | tr '/:@' '___')"; }
tag_digest() { cat "$STATE/tags/$(printf '%s' "$1" | tr '/:@' '___')" 2>/dev/null || echo missing; }
count_calls() { grep -c -- "$1" "$STATE/calls" || true; }

# scenario <description>: mockserver/mockserver:latest and :99.99.0 are the release digest,
# the legacy tag holds an old image.
scenario() {
  echo "--- $1"
  rm -rf "$STATE"; mkdir -p "$STATE/tags"; : > "$STATE/calls"
  set_tag mockserver/mockserver:latest "$DIGEST_RELEASE"
  set_tag mockserver/mockserver:99.99.0 "$DIGEST_RELEASE"
  set_tag "$LEGACY" "$DIGEST_OLD"
}
# run_component <--execute|--dry-run> [RELEASE_TYPE]: exit code in $rc, output in $WORK/out.
run_component() {
  rc=0
  env -u CREATE_VERSIONED_SITE -u NEXT_VERSION PATH="$WORK/bin:$PATH" STUB_STATE="$STATE" \
    DIGEST_OTHER="$DIGEST_OTHER" RELEASE_VERSION=99.99.0 OLD_VERSION=99.98.0 RELEASE_TYPE="${2:-full}" \
    "$COMPONENT" "$1" > "$WORK/out" 2>&1 || rc=$?
}
expect_rc() { # <0|nonzero>
  if [[ "$1" == "0" && "$rc" == "0" ]] || [[ "$1" == "nonzero" && "$rc" != "0" ]]; then
    pass "exit $rc"
  else
    fail "exit $rc, want $1:"; sed 's/^/       /' "$WORK/out" >&2
  fi
}
expect_output() { # <fixed string>
  if grep -qF -- "$1" "$WORK/out"; then pass "output says: $1"; else fail "output lacks: $1"; sed 's/^/       /' "$WORK/out" >&2; fi
}

scenario "copies the release index to the legacy tag by digest"
run_component --execute
expect_rc 0
expect_eq "legacy tag serves the release digest" "$DIGEST_RELEASE" "$(tag_digest "$LEGACY")"
expect_eq "one copy, by digest, to the legacy latest tag only" \
  "docker buildx imagetools create --tag $LEGACY mockserver/mockserver@$DIGEST_RELEASE" \
  "$(grep -- 'imagetools create' "$STATE/calls")"
expect_eq "no other tag written" "3" "$(find "$STATE/tags" -type f | wc -l | tr -d ' ')"
expect_eq "logged in with the release Docker Hub secret" "1" "$(count_calls 'secretsmanager get-secret-value --secret-id mockserver-release/dockerhub ')"
expect_eq "docker login once" "1" "$(count_calls '^docker login ')"

scenario "re-run when the legacy tag already serves the release digest"
set_tag "$LEGACY" "$DIGEST_RELEASE"
run_component --execute
expect_rc 0
expect_output "nothing to do"
expect_eq "no copy" "0" "$(count_calls 'imagetools create')"

scenario "the legacy tag does not exist yet"
rm -f "$STATE/tags/$(printf '%s' "$LEGACY" | tr '/:@' '___')"
run_component --execute
expect_rc 0
expect_eq "legacy tag serves the release digest" "$DIGEST_RELEASE" "$(tag_digest "$LEGACY")"

scenario "the copy lands a different digest"
: > "$STATE/corrupt"
run_component --execute
expect_rc nonzero
expect_output "does not serve $DIGEST_RELEASE after the copy"

scenario "Docker Hub denies the push"
: > "$STATE/deny-push"
run_component --execute
expect_rc nonzero
expect_output "check-release-credentials.sh"
expect_eq "push retried 3 times" "3" "$(count_calls 'imagetools create')"
expect_eq "legacy tag unchanged" "$DIGEST_OLD" "$(tag_digest "$LEGACY")"

scenario "mockserver/mockserver:latest is not this release's image"
set_tag mockserver/mockserver:latest "$DIGEST_OTHER"
run_component --execute
expect_rc nonzero
expect_output "not the 99.99.0 image"
expect_eq "no copy" "0" "$(count_calls 'imagetools create')"
expect_eq "legacy tag unchanged" "$DIGEST_OLD" "$(tag_digest "$LEGACY")"

scenario "the release image cannot be resolved"
rm -f "$STATE/tags/mockserver_mockserver_99.99.0"
run_component --execute
expect_rc nonzero
expect_output "could not resolve the digest of mockserver/mockserver:99.99.0"
expect_eq "no copy" "0" "$(count_calls 'imagetools create')"

scenario "docker login fails"
: > "$STATE/login-fails"
run_component --execute
expect_rc nonzero
expect_eq "no copy" "0" "$(count_calls 'imagetools create')"

scenario "dry-run"
run_component --dry-run
expect_rc 0
expect_output "[DRY RUN] skip: copy"
expect_eq "no docker or aws call" "0" "$(wc -l < "$STATE/calls" | tr -d ' ')"

scenario "RELEASE_TYPE=maven-only skips"
run_component --execute maven-only
expect_rc 0
expect_eq "no docker or aws call" "0" "$(wc -l < "$STATE/calls" | tr -d ' ')"

echo "--- the release wiring"
step=$(awk '/release-runner.sh docker-legacy-latest"/{on=1; next} on&&/^ *$/{exit} on{print}' "$REPO_ROOT/.buildkite/release-pipeline.yml")
expect_eq "the pipeline step soft-fails" "1" "$(grep -cxF '    soft_fail: true' <<<"$step" || true)"
expect_eq "the pipeline step runs on the release queue" "1" "$(grep -cxF '    agents: { queue: "release" }' <<<"$step" || true)"
expect_eq "release.sh runs it last" "docker-legacy-latest" \
  "$(awk '/^ALL_COMPONENTS=\(/{on=1; next} on&&/^\)/{exit} on&&!/^ *#/{gsub(/ /,""); last=$0} END{print last}' "$REPO_ROOT/scripts/release/release.sh")"

echo "--- the preflight probe reads push capability from the registry token"
expect_eq "it is a non-blocking preflight check of the release Docker Hub secret" "1" \
  "$(grep -cxF '  "mockserver-release/dockerhub|0|probe_dockerhub_legacy_push|Docker Hub push: jamesdbloom/mockserver"' "$CRED")"
fns=$(awk '/^(secret_field|dockerhub_granted_actions|dockerhub_push_verdict|probe_dockerhub_legacy_push)\(\) \{$/{on=1} on{print} on&&/^}$/{on=0}' "$CRED")
expect_eq "found the probe functions" "4" "$(grep -cE '^[a-z_]+\(\) \{$' <<<"$fns")"
repo_line=$(grep -E '^DOCKERHUB_LEGACY_REPO=' "$CRED")
b64url() { printf '%s' "$1" | base64 | tr '+/' '-_' | tr -d '=\n'; }
jwt() { printf '%s.%s.c2ln' "$(b64url '{"alg":"RS256","typ":"JWT"}')" "$(b64url "$1")"; }
grant() { jwt "{\"access\":[{\"type\":\"repository\",\"name\":\"$1\",\"actions\":$2}]}"; }
SECRET='{"username":"stub-user","token":"SENTINEL-TOKEN"}'
# probe <http-status> <response body> [secret]: runs the probe against a stub curl that
# records its argv, URL and -K config, and prints "<outcome>\t<note>".
# shellcheck disable=SC2034,SC2329  # read and called by the eval'd probe
probe() {
  (
    STUB_HTTP="$1" STUB_BODY="$2"
    WORKDIR="$WORK" CURL_TIMEOUT=5 UA=test
    new_tmp() { mktemp "$WORKDIR/f.XXXXXX"; }
    curl() {
      local o="" k="" url=""
      printf '%s\n' "$*" > "$WORK/curl-argv"
      while [[ $# -gt 0 ]]; do
        case "$1" in -o) o="$2"; shift ;; -K) k="$2"; shift ;; -w|-A|--max-time) shift ;; -*) ;; *) url="$1" ;; esac
        shift
      done
      printf '%s\n' "$url" > "$WORK/curl-url"
      cp "$k" "$WORK/curl-cfg"
      [[ "$STUB_HTTP" == 000 ]] && { printf 000; return 7; }
      printf '%s' "$STUB_BODY" > "$o"
      printf '%s' "$STUB_HTTP"
    }
    eval "$repo_line"
    eval "$fns"
    probe_dockerhub_legacy_push "${3:-$SECRET}"
  )
}
expect_probe() { # description expected-outcome http-status body [secret]
  local out got
  rm -f "$WORK"/curl-*
  out="$(probe "$3" "$4" "${5:-}")"
  got="$(printf '%s\n' "$out" | cut -f1)"
  expect_eq "$1" "$2" "$got"
  if grep -qF SENTINEL-TOKEN <<<"$out"; then fail "$1: the token is in the probe output"; fi
  # The gate annotates an optional credential only when its note starts with WARNING:.
  case "$2" in
    DENIED|INDETERMINATE)
      if [[ "$(printf '%s\n' "$out" | cut -f2-)" == WARNING:* ]]; then
        pass "$1: the note is a WARNING, so the gate annotates it"
      else
        fail "$1: the note is not a WARNING: $out"
      fi ;;
  esac
}
expect_probe "push granted -> VALID" "VALID" 200 "{\"token\":\"$(grant jamesdbloom/mockserver '["pull","push"]')\"}"
expect_eq "the token request asks for pull,push on jamesdbloom/mockserver" \
  "https://auth.docker.io/token?service=registry.docker.io&scope=repository:jamesdbloom/mockserver:pull,push" \
  "$(cat "$WORK/curl-url")"
expect_eq "the credential reaches curl through a -K file" 'user = "stub-user:SENTINEL-TOKEN"' "$(cat "$WORK/curl-cfg")"
if grep -qF SENTINEL-TOKEN "$WORK/curl-argv"; then fail "the token is on curl's command line"; else pass "the token is not on curl's command line"; fi
expect_probe "access_token field is read too" "VALID" 200 "{\"access_token\":\"$(grant jamesdbloom/mockserver '["push","pull"]')\"}"
expect_probe "wildcard grant -> VALID" "VALID" 200 "{\"token\":\"$(grant jamesdbloom/mockserver '["*"]')\"}"
expect_probe "pull only (no push permission) -> DENIED" "DENIED" 200 "{\"token\":\"$(grant jamesdbloom/mockserver '["pull"]')\"}"
expect_probe "nothing granted -> DENIED" "DENIED" 200 "{\"token\":\"$(jwt '{"access":[]}')\"}"
expect_probe "push granted on another repository only -> DENIED" "DENIED" 200 "{\"token\":\"$(grant mockserver/mockserver '["pull","push"]')\"}"
expect_probe "credential refused -> REJECTED" "REJECTED" 401 '{"details":"incorrect username or password"}'
expect_probe "auth.docker.io unreachable -> INDETERMINATE" "INDETERMINATE" 000 ""
expect_probe "unexpected HTTP 500 -> INDETERMINATE" "INDETERMINATE" 500 "oops"
expect_probe "opaque token -> INDETERMINATE" "INDETERMINATE" 200 '{"token":"not-a-jwt"}'
expect_probe "token with no access claim -> INDETERMINATE" "INDETERMINATE" 200 "{\"token\":\"$(jwt '{"sub":"x"}')\"}"
expect_probe "secret with no token -> MALFORMED" "MALFORMED" 200 "" '{"username":"stub-user"}'
expect_eq "no request for a malformed secret" "no" "$([[ -e "$WORK/curl-url" ]] && echo yes || echo no)"

completed=true
if [[ "$failures" -gt 0 ]]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
echo "all checks passed"
