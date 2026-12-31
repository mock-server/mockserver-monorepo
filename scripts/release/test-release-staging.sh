#!/usr/bin/env bash
# Tests ensure_release_staging_dir in _lib.sh, the one folder release scripts stage secrets in:
# it creates the folder 0700, tightens an existing one to 0700, and refuses a link, a non-folder,
# or a folder it cannot create or set to 0700. Uses a scratch folder, never the real one.
# No AWS, no network, no Docker.
#
#   ./scripts/release/test-release-staging.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source-path=SCRIPTDIR source=_lib.sh
source "$SCRIPT_DIR/_lib.sh"

mkdir -p "$REPO_ROOT/.tmp"
WORK="$(mktemp -d "$REPO_ROOT/.tmp/release-staging-test.XXXXXX")"
completed=false
# A parse error can end the script with status 0 under bash 3.2 (macOS), so a run that
# stops before the last line fails here.
cleanup() {
  local rc=$?
  chmod -R u+rwx "$WORK" 2>/dev/null || true
  rm -rf "$WORK"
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
mode_of() { if stat -f %Lp "$1" >/dev/null 2>&1; then stat -f %Lp "$1"; else stat -c %a "$1"; fi; }
# Runs the helper on folder $1 in a subshell; prints "ok" or "refused".
staged() { if ( RELEASE_STAGING_DIR="$1"; ensure_release_staging_dir ) 2>/dev/null; then echo ok; else echo refused; fi; }
check() { # description expected actual
  if [[ "$2" == "$3" ]]; then pass "$1"; else fail "$1: expected '$2', got '$3'"; fi
}

echo "--- ensure_release_staging_dir"
check "a missing folder is created" ok "$(staged "$WORK/new")"
check "  with mode 700" 700 "$(mode_of "$WORK/new")"

mkdir -m 755 "$WORK/loose"
check "an existing 755 folder is accepted" ok "$(staged "$WORK/loose")"
check "  and set to 700" 700 "$(mode_of "$WORK/loose")"

mkdir -m 755 "$WORK/target"
ln -s "$WORK/target" "$WORK/link"
check "a link is refused" refused "$(staged "$WORK/link")"
check "  and its target keeps its mode" 755 "$(mode_of "$WORK/target")"

: > "$WORK/file"
check "a regular file is refused" refused "$(staged "$WORK/file")"

if [[ "$(id -u)" != 0 ]]; then  # root ignores the 500 mode
  mkdir -m 500 "$WORK/locked"
  check "a folder that cannot be created is refused" refused "$(staged "$WORK/locked/new")"
fi

mkdir -p "$WORK/bin" && printf '#!/bin/sh\nexit 1\n' > "$WORK/bin/chmod" && chmod +x "$WORK/bin/chmod"
mkdir -m 755 "$WORK/stuck"
check "a folder that cannot be set to 700 is refused" refused "$(PATH="$WORK/bin:$PATH" staged "$WORK/stuck")"

check "the real staging folder is the one the agent sandbox denies" "$REPO_ROOT/.release-staging" "$RELEASE_STAGING_DIR"

completed=true
if [[ "$failures" -gt 0 ]]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
echo "all checks passed"
