#!/usr/bin/env bash
# Unit tests for the SES email forwarder Lambda (terraform/ses-email-forwarding),
# on the Node.js major its Lambda runtime uses (lambda.tf `runtime`).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
output="$(mktemp)"
trap 'rm -f "$output"' EXIT

TEST_FILE="test/forwarder.test.js"

# TAP output ends with "# tests N", "# pass N" ... summary lines, checked below.
"$SCRIPT_DIR/../run-in-docker.sh" \
  -i node:24 \
  -w /build/terraform/ses-email-forwarding \
  --harden \
  -- node --test --test-reporter=tap --test-timeout=60000 "$TEST_FILE" | tee "$output"

# The last summary line wins: a test printing a fake one comes earlier.
summary() { sed -n "s/^# $1 \([0-9][0-9]*\)\$/\1/p" "$output" | tail -n 1; }
tests="$(summary tests)"
pass="$(summary pass)"
skipped="$(summary skipped)"
todo="$(summary todo)"

# node --test passes a file that defines no tests (or exits early), reporting
# the file itself as the one test, so that result counts as zero tests too.
if grep -Eq "^(not )?ok [0-9]+ - ${TEST_FILE//./\\.}\$" "$output"; then
  tests=0
fi
# A skipped or todo suite is not counted in "# skipped" or "# todo", so look
# for the directive on any result line, nested ones included.
directives=0
if grep -Eq '^[[:space:]]*(not )?ok [0-9]+ - .*# (SKIP|TODO)' "$output"; then
  directives=1
fi
if [[ -z "$tests" || "$tests" -eq 0 || "$pass" != "$tests" || "$skipped" != 0 || "$todo" != 0 || "$directives" != 0 ]]; then
  echo "+++ :x: SES forwarder tests: every test must run and pass" \
    "(tests '${tests:-missing}', pass '${pass:-missing}', skipped '${skipped:-missing}'," \
    "todo '${todo:-missing}', SKIP/TODO results: ${directives})" >&2
  exit 1
fi
echo "SES forwarder tests: $tests ran and passed"
