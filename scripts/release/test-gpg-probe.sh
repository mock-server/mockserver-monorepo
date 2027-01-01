#!/usr/bin/env bash
# Tests probe_gpg in check-release-credentials.sh with a throwaway key it generates: a good
# key in a checkout path as deep as the release queue's, a wrong passphrase, bad key data,
# an agent that cannot start, and the clean-up of the agent and its socket folder.
# No AWS, no network, no Docker. Needs gpg with its agent (the release queue has it).
#
#   ./scripts/release/test-gpg-probe.sh
#   CRED_UNDER_TEST=<copy of check-release-credentials.sh> ./scripts/release/test-gpg-probe.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
CRED="${CRED_UNDER_TEST:-$SCRIPT_DIR/check-release-credentials.sh}"

for tool in gpg gpgconf gpg-connect-agent jq; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    if [[ "${BUILDKITE:-}" == true ]]; then echo "FAIL $tool is not installed on this agent" >&2; exit 1; fi
    echo "skipped: $tool is not installed"; exit 0
  fi
done

mkdir -p "$REPO_ROOT/.tmp"
WORK="$(mktemp -d "$REPO_ROOT/.tmp/gpg-probe-test.XXXXXX")"
# The key is made in a short folder so its own agent socket fits, whatever the checkout path.
KEYGEN="$(mktemp -d "${TMPDIR:-/tmp}/gpgkey.XXXXXX")"
(( ${#KEYGEN} < 80 )) || { rm -rf "$KEYGEN"; KEYGEN="$(mktemp -d /tmp/gpgkey.XXXXXX)"; }
SHALLOW="$(mktemp -d "${TMPDIR:-/tmp}/gpgcc.XXXXXX")"
(( ${#SHALLOW} < 60 )) || { rm -rf "$SHALLOW"; SHALLOW="$(mktemp -d /tmp/gpgcc.XXXXXX)"; }
socket_folders() { find "$HOME" -maxdepth 1 -name '.mockserver-gpg.*' 2>/dev/null | sort; }
before="$(socket_folders)"
completed=false
# A parse error can end the script with status 0 under bash 3.2 (macOS), so a run that
# stops before the last line fails here.
cleanup() {
  local rc=$? pid dir
  gpgconf --homedir "$KEYGEN" --kill all >/dev/null 2>&1 || true
  # Agents a probe under test left behind (the pre-fix probe never stopped its agent).
  for pid in $(ps -A -o pid= -o args= 2>/dev/null | awk -v w="$WORK" -v s="$SHALLOW" \
      'index($0, "gpg-agent") && (index($0, w) || index($0, s)) {print $1}'); do
    kill "$pid" 2>/dev/null || true
  done
  # Socket folders a failing probe left: only those that were not there before the run.
  while IFS= read -r dir; do
    [[ -n "$dir" && "${dir#"$HOME"/.mockserver-gpg.}" != */* && -d "$dir" && ! -L "$dir" ]] && rm -rf "$dir"
  done < <(grep -vxF -f <(printf '%s\n' "$before") <<<"$(socket_folders)" || true)
  rm -rf "${WORK:?}" "${KEYGEN:?}" "${SHALLOW:?}"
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
expect_status() { # description expected-status note-substring output
  if [[ "${4%%$'\t'*}" == "$2" && "$4" == *"$3"* ]]; then
    pass "$1 -> $2: ${4#*$'\t'}"
  else
    fail "$1: expected $2 with '$3', got: ${4//$'\t'/ | }"
  fi
}

echo "--- throwaway key"
printf 'throwaway-pass\n' > "$KEYGEN/pass"
GNUPGHOME="$KEYGEN" gpg --batch --pinentry-mode loopback --passphrase-file "$KEYGEN/pass" \
  --quick-gen-key 'Throwaway Probe Test <probe-test@example.invalid>' ed25519 sign 1d >/dev/null 2>&1
KEY_B64="$(GNUPGHOME="$KEYGEN" gpg --batch --pinentry-mode loopback --passphrase-file "$KEYGEN/pass" \
  --export-secret-keys | base64 | tr -d '\n')"
PUB_B64="$(GNUPGHOME="$KEYGEN" gpg --batch --export | base64 | tr -d '\n')"
gpgconf --homedir "$KEYGEN" --kill all >/dev/null 2>&1
# A key that expired in 2020: made with a faked clock, in its own home.
mkdir -m 700 "$KEYGEN/expired" "$KEYGEN/rsa"
gpg_at_2020() { GNUPGHOME="$KEYGEN/expired" gpg --batch --faked-system-time 20200101T000000 --pinentry-mode loopback --passphrase-file "$KEYGEN/pass" "$@"; }
gpg_at_2020 --quick-gen-key 'Expired Probe Test <probe-test@example.invalid>' ed25519 sign 1d >/dev/null 2>&1
EXPIRED_B64="$(gpg_at_2020 --export-secret-keys 2>/dev/null | base64 | tr -d '\n')"
gpgconf --homedir "$KEYGEN/expired" --kill all >/dev/null 2>&1
# An unprotected RSA key, whose secret numbers the test corrupts below.
GNUPGHOME="$KEYGEN/rsa" gpg --batch --pinentry-mode loopback --passphrase '' \
  --quick-gen-key 'RSA Probe Test <probe-test@example.invalid>' rsa2048 sign 1d >/dev/null 2>&1
GNUPGHOME="$KEYGEN/rsa" gpg --batch --export-secret-keys > "$KEYGEN/rsa.bin"
gpgconf --homedir "$KEYGEN/rsa" --kill all >/dev/null 2>&1
[[ -n "$KEY_B64" && -n "$PUB_B64" && -n "$EXPIRED_B64" && -s "$KEYGEN/rsa.bin" ]] \
  || { echo "FAIL could not generate the throwaway keys" >&2; exit 1; }
secret() { jq -cn --arg k "$1" --arg p "$2" '{key: $k, passphrase: $p}'; }
pass "generated"

names='secret_field|new_tmpdir|gpg_fit_sockets|gpg_reason|gpg_stop_home|gpg_verdict|stop_probe_gpg_agents|probe_gpg'
fns=$(awk -v re="^(${names})[(][)] [{]" '$0 ~ re && /}$/ {print; next} $0 ~ re {on=1} on{print} on&&/^}$/{on=0}' "$CRED")
consts=$(grep -E '^GPG_(SOCKET_[A-Z_]+|AGENT_UNREACHABLE)=' "$CRED" || true)
eval "$consts"
eval "$fns"

# The release queue's checkout is /var/lib/buildkite-agent/builds/<agent>/mockserver/<pipeline>.
deep_workdir() {
  local d="$WORK/deep/$1/builds/buildkite-mockserver-release-95bef2c5-i-0d18a30e2964f19ab-1/mockserver/mockserver-release-preflight/.release-staging"
  mkdir -p "$d"
  mktemp -d "$d/credcheck.XXXXXX"
}
agents_under() { pgrep -f -- "gpg-agent --homedir $1" | wc -l | tr -d ' '; }
# Checked as soon as the probe returns: it must have stopped its agent, not left it to exit.
no_agents() { [[ "$(agents_under "$1")" == 0 ]]; }
# Usage: patched FILE OFFSET BYTE — FILE with the byte at OFFSET set to BYTE (decimal), as base64.
patched() {
  local f="$WORK/patched.bin"
  cp "$1" "$f"
  printf '%b' "\\0$(printf '%03o' "$3")" | dd of="$f" bs=1 seek="$2" conv=notrunc 2>/dev/null
  base64 < "$f" | tr -d '\n'
}
byte_at() { od -An -tu1 -j"$2" -N1 "$1" | tr -d ' '; }

echo "--- good key in a checkout path as deep as the release queue's"
WORKDIR="$(deep_workdir good)"
if [[ ${#WORKDIR} -gt 140 ]]; then pass "work folder is ${#WORKDIR} bytes, too long for a socket"; else fail "work folder is only ${#WORKDIR} bytes"; fi
out="$(probe_gpg "$(secret "$KEY_B64" throwaway-pass)")"
expect_status "good key, right passphrase" VALID "passphrase unlocked it" "$out"
if no_agents "$WORK/deep/good"; then pass "its gpg-agent was stopped"; else fail "a gpg-agent is still running for $WORK/deep/good"; fi
expect_status "wrong passphrase" REJECTED "did not unlock" "$(probe_gpg "$(secret "$KEY_B64" wrong-pass)")"
expect_status "empty passphrase" REJECTED "did not unlock" "$(probe_gpg "$(secret "$KEY_B64" "")")"
expect_status "expired key" REJECTED "Unusable secret key" "$(probe_gpg "$(secret "$EXPIRED_B64" throwaway-pass)")"

echo "--- bad key data is MALFORMED"
expect_status "key that is not base64" MALFORMED "base64" "$(probe_gpg "$(secret '!!not base64!!' x)")"
expect_status "base64 of random bytes" MALFORMED "not an OpenPGP secret key" \
  "$(probe_gpg "$(secret "$(head -c 300 /dev/urandom | base64 | tr -d '\n')" x)")"
expect_status "public key only" MALFORMED "not an OpenPGP secret key" "$(probe_gpg "$(secret "$PUB_B64" x)")"
expect_status "no key field" MALFORMED "missing key field" "$(probe_gpg '{"passphrase":"x"}')"
# The v4 ed25519 secret key packet: 2 header bytes, 51 public bytes, then S2K usage 254
# and the protection cipher. An unknown cipher (248) makes the import itself fail.
printf '%s' "$KEY_B64" | base64 -d > "$WORK/key.bin"
if [[ "$(byte_at "$WORK/key.bin" 53)" == 254 ]]; then
  expect_status "secret part with an unknown cipher (import fails)" MALFORMED "did not import" \
    "$(probe_gpg "$(secret "$(patched "$WORK/key.bin" 54 248)" throwaway-pass)")"
else
  fail "the throwaway key's secret part is not where the test expects it (byte 53 is $(byte_at "$WORK/key.bin" 53))"
fi
expect_status "corrupt RSA secret numbers (imports, cannot sign)" MALFORMED "cannot sign" \
  "$(probe_gpg "$(secret "$(patched "$KEYGEN/rsa.bin" 500 0)" "")")"
# gpg relays the agent's own verdict on a key it refuses; that is bad data, not a bad host.
# shellcheck disable=SC2329  # the stub gpg is called by the eval'd probe
out="$( gpg() { if [[ " $* " == *" --import "* ]]; then echo "gpg: key 0123456789ABCDEF: error sending to agent: Bad secret key" >&2; return 2; fi; command gpg "$@"; }
        WORKDIR="$(deep_workdir agent-refuses)"; probe_gpg "$(secret "$KEY_B64" throwaway-pass)" )"
expect_status "the agent refuses the key's secret part" MALFORMED "Bad secret key" "$out"
# shellcheck disable=SC2329  # the stub gpg is called by the eval'd probe
out="$( gpg() { if [[ " $* " == *" --import "* ]]; then echo "gpg: can't connect to the gpg-agent: IPC connect call failed" >&2; return 2; fi; command gpg "$@"; }
        WORKDIR="$(deep_workdir agent-gone)"; probe_gpg "$(secret "$KEY_B64" throwaway-pass)" )"
expect_status "the agent goes away during the import" INDETERMINATE "IPC connect call failed" "$out"

echo "--- an agent that cannot start is INDETERMINATE, with the reason"
if declare -F gpg_fit_sockets >/dev/null; then
  eval "$(declare -f gpg_fit_sockets | sed '1s/^gpg_fit_sockets/real_gpg_fit_sockets/')"
  # A non-empty folder where the agent's socket goes: it cannot bind, as with a stale mount.
  gpg_fit_sockets() {
    real_gpg_fit_sockets "$@" || return
    [[ -f "$1/.socket-folder" ]] && { mkdir "$(cat "$1/.socket-folder")/S.gpg-agent"; : > "$(cat "$1/.socket-folder")/S.gpg-agent/x"; }
    return 0
  }
fi
WORKDIR="$(deep_workdir blocked)"
out="$(probe_gpg "$(secret "$KEY_B64" throwaway-pass)")"
expect_status "agent socket cannot be bound" INDETERMINATE "gpg-agent did not start" "$out"
if declare -F real_gpg_fit_sockets >/dev/null; then
  eval "$(declare -f real_gpg_fit_sockets | sed '1s/^real_gpg_fit_sockets/gpg_fit_sockets/')"
fi
WORKDIR="$(deep_workdir longhome)"
out="$(HOME="/home/$(printf 'x%.0s' {1..80})" probe_gpg "$(secret "$KEY_B64" throwaway-pass)")"
expect_status "no short folder for the socket (long HOME)" INDETERMINATE "HOME" "$out"

echo "--- clean-up"
WORKDIR="$SHALLOW"
out="$(probe_gpg "$(secret "$KEY_B64" throwaway-pass)")"
expect_status "good key in a short path, no redirect needed" VALID "passphrase unlocked it" "$out"
if no_agents "$SHALLOW"; then pass "its gpg-agent was stopped"; else fail "a gpg-agent is still running for $SHALLOW"; fi
# What the EXIT trap runs after an interrupted probe: an agent left under WORKDIR is stopped.
WORKDIR="$(deep_workdir interrupted)"
if declare -F stop_probe_gpg_agents >/dev/null && declare -F gpg_fit_sockets >/dev/null; then
  h="$(mktemp -d "$WORKDIR/gnupg.XXXXXX")"
  gpg_fit_sockets "$h" >/dev/null && gpg-connect-agent --homedir "$h" 'getinfo pid' /bye >/dev/null 2>&1
  if [[ "$(agents_under "$WORKDIR")" != 0 ]]; then pass "an interrupted probe's agent is running"; else fail "could not start an agent to interrupt"; fi
  stop_probe_gpg_agents
  if no_agents "$WORKDIR"; then pass "the EXIT trap's clean-up stops it"; else fail "the EXIT trap's clean-up left a gpg-agent running"; fi
else
  fail "the probe has no clean-up for an interrupted run (stop_probe_gpg_agents)"
fi
if grep -qxF "trap 'stop_probe_gpg_agents; rm -rf \"\$WORKDIR\"' EXIT" "$CRED"; then
  pass "the EXIT trap stops the agents before removing WORKDIR"
else
  fail "the EXIT trap does not stop the probe's agents"
fi
after="$(socket_folders)"
if [[ "$after" == "$before" ]]; then
  pass "no socket folder left in HOME"
else
  fail "socket folder(s) left in HOME: $(grep -vxF -f <(printf '%s\n' "$before") <<<"$after" | tr '\n' ' ')"
fi

completed=true
if [[ "$failures" -gt 0 ]]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
echo "all checks passed"
