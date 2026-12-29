#!/usr/bin/env bash
# Tests the expectation JSON Schema publish (components/schema.sh) and the helpers
# verify.sh checks the live schema with (schema_problems, published_schema_problems in
# _lib.sh). Runs schema.sh --dry-run, then serves files over file:// and a local HTTP
# server. No AWS, no network beyond localhost, no Docker.
#
#   ./scripts/release/test-schema-publish.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source-path=SCRIPTDIR source=_lib.sh
source "$SCRIPT_DIR/_lib.sh"

mkdir -p "$REPO_ROOT/.tmp"
WORK="$(mktemp -d "$REPO_ROOT/.tmp/schema-publish-test.XXXXXX")"
SERVER_PID=""
completed=false
# A parse error can end the script with status 0 under bash 3.2 (macOS), so a run that
# stops before the last line fails here.
cleanup() {
  local rc=$?
  if [[ -n "$SERVER_PID" ]]; then
    kill "$SERVER_PID" 2>/dev/null || true
    wait "$SERVER_PID" 2>/dev/null || true
  fi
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
expect_line() { # description expected-line output
  if grep -qxF -- "$2" <<<"$3"; then pass "$1"; else fail "$1: no line '$2' in: $3"; fi
}

VERSION=99.99.0
OUT="$REPO_ROOT/.tmp/schema"
COMMITTED="$EXPECTATION_SCHEMA_DIR/expectation.json"
# Every file at every location, as "<location><file>" lines, sorted.
expected_files() {
  local location file
  while IFS= read -r location; do
    for file in "${EXPECTATION_SCHEMA_FILES[@]}"; do echo "$location$file"; done
  done < <(expectation_schema_locations "$VERSION") | sort
}

echo "--- the publish locations: /schema/, /schema/latest/ and /schema/<version>/"
expect_eq "expectation_schema_locations" "$(printf '%s\n' "" "latest/" "$VERSION/")" \
  "$(expectation_schema_locations "$VERSION")"

echo "--- schema.sh --dry-run builds every file at every location"
if env RELEASE_VERSION="$VERSION" OLD_VERSION=99.98.0 RELEASE_TYPE=full \
     "$SCRIPT_DIR/components/schema.sh" --dry-run > "$WORK/schema.log" 2>&1; then
  pass "schema.sh --dry-run exits 0"
else
  fail "schema.sh --dry-run failed: $(tail -5 "$WORK/schema.log")"
fi
for location in "" "latest/" "$VERSION/"; do
  for file in "${EXPECTATION_SCHEMA_FILES[@]}"; do
    built="$OUT/$location$file"
    id="https://www.mock-server.com/schema/$location$file"
    if [[ ! -f "$built" ]]; then fail "$location$file not built"; continue; fi
    expect_eq "$location$file: \$schema is draft-07" "$JSON_SCHEMA_DRAFT_07" "$(jq -r '.["$schema"]' "$built")"
    expect_eq "$location$file: \$id is its own URL" "$id" "$(jq -r '.["$id"]' "$built")"
    expect_eq "$location$file: no problems" "" "$(schema_problems "$EXPECTATION_SCHEMA_DIR/$file" "$built" "$id")"
    # Apart from the root $schema and $id, the published file is the committed copy.
    expect_eq "$location$file: otherwise the committed copy" \
      "$(jq -S 'del(.["$schema"], .["$id"])' "$EXPECTATION_SCHEMA_DIR/$file")" \
      "$(jq -S 'del(.["$schema"], .["$id"])' "$built")"
  done
done
expect_eq "schema.sh builds exactly every location's files" "$(expected_files)" \
  "$(cd "$OUT" && find . -type f | sed 's|^\./||' | sort)"

echo "--- verify.sh checks every location (its JSON Schema loop, run with a stub check_schema)"
VERIFY="$SCRIPT_DIR/components/verify.sh"
verify_loop="$(sed -n '/^log_info "== JSON Schema =="$/,/^done < <(/p' "$VERIFY")"
loops="$(grep -c '^done < <(expectation_schema_locations "\$V")$' <<<"$verify_loop" || true)"
expect_eq "verify.sh's loop reads expectation_schema_locations" "1" "$loops"
checked=""
if [[ "$loops" == "1" ]]; then
  checked="$(
    # shellcheck disable=SC2329  # called by the verify.sh loop run below
    check_schema() { echo "${2#"$EXPECTATION_SCHEMA_BASE_URL"/} $3 $4"; }
    log_info() { :; }
    # shellcheck disable=SC2034  # read by the verify.sh loop
    V="$VERSION"
    eval "$verify_loop"
  )"
fi
expect_eq "verify.sh checks exactly every location's files" "$(expected_files)" "$(cut -d' ' -f1 <<<"$checked" | sort)"
expect_eq "each against its committed copy and its own \$id" "0" \
  "$(while read -r path committed id; do
       [[ "$committed" == "$EXPECTATION_SCHEMA_DIR/${path##*/}" && "$id" == "$EXPECTATION_SCHEMA_BASE_URL/$path" ]] || echo bad
     done <<<"$checked" | grep -c bad || true)"

echo "--- schema.sh refuses a broken committed copy (run from a scratch copy of the scripts)"
scratch_schema_sh() { # scratch-name -> runs that copy's schema.sh --dry-run; returns its status
  env RELEASE_VERSION="$VERSION" OLD_VERSION=99.98.0 RELEASE_TYPE=full \
    "$WORK/$1/scripts/release/components/schema.sh" --dry-run > "$WORK/$1.log" 2>&1
}
for scratch in broken subschema absent official-id; do
  mkdir -p "$WORK/$scratch/scripts/release/components" "$WORK/$scratch/scripts/release/images" \
    "$WORK/$scratch/jekyll-www.mock-server.com/schema"
  cp "$SCRIPT_DIR/_lib.sh" "$WORK/$scratch/scripts/release/"
  cp "$SCRIPT_DIR/images/Dockerfile" "$WORK/$scratch/scripts/release/images/"
  cp "$SCRIPT_DIR/components/schema.sh" "$WORK/$scratch/scripts/release/components/"
  cp "$EXPECTATION_SCHEMA_DIR"/*.json "$WORK/$scratch/jekyll-www.mock-server.com/schema/"
done
jq 'del(.definitions.httpChaosProfile)' "$EXPECTATION_SCHEMA_DIR/expectations.json" \
  > "$WORK/broken/jekyll-www.mock-server.com/schema/expectations.json"
# The definition is gone from both sides, so only the dangling $ref can catch it.
if scratch_schema_sh broken; then fail "a dangling \$ref in a committed copy was published"; else pass "a dangling \$ref fails schema.sh"; fi
expect_eq "it names the dangling \$ref" "3" "$(grep -c 'dangling \$ref: #/definitions/httpChaosProfile' "$WORK/broken.log" || true)"
expect_eq "it uploads nothing" "0" "$(grep -c 'skip: aws s3 sync' "$WORK/broken.log" || true)"
# The root keeps its own nonNegativeInteger, so only $id scoping can catch this.
jq 'del(.definitions["draft-07"].definitions.nonNegativeInteger)' "$EXPECTATION_SCHEMA_DIR/expectations.json" \
  > "$WORK/subschema/jekyll-www.mock-server.com/schema/expectations.json"
if scratch_schema_sh subschema; then fail "a \$ref dangling inside the draft-07 subschema was published"; else pass "a \$ref dangling inside the draft-07 subschema fails schema.sh"; fi
expect_eq "it names the \$ref and its scope at every location" "3" \
  "$(grep -c 'dangling \$ref: #/definitions/nonNegativeInteger (in urn:mockserver:schema:draft-07)' "$WORK/subschema.log" || true)"
expect_eq "it uploads nothing here either" "0" "$(grep -c 'skip: aws s3 sync' "$WORK/subschema.log" || true)"
jq '.definitions["draft-07"]["$id"] = "http://json-schema.org/draft-07/schema#"' "$EXPECTATION_SCHEMA_DIR/expectation.json" \
  > "$WORK/official-id/jekyll-www.mock-server.com/schema/expectation.json"
if scratch_schema_sh official-id; then fail "a committed copy with the official draft-07 \$id was published"; else pass "the official draft-07 \$id fails schema.sh"; fi
expect_eq "it names the \$id at every location" "3" \
  "$(grep -c '\$id taken from a JSON Schema meta-schema: http://json-schema.org/draft-07/schema#' "$WORK/official-id.log" || true)"
expect_eq "it uploads nothing either" "0" "$(grep -c 'skip: aws s3 sync' "$WORK/official-id.log" || true)"
rm "$WORK/absent/jekyll-www.mock-server.com/schema/expectation.json"
if scratch_schema_sh absent; then fail "a missing committed copy was ignored"; else pass "a missing committed copy fails schema.sh"; fi
expect_eq "it names the missing file" "1" "$(grep -c 'Missing committed schema: .*/schema/expectation.json' "$WORK/absent.log" || true)"

echo "--- schema_problems reports what was wrong with the live schema"
jq 'del(.definitions.httpChaosProfile)' "$OUT/expectation.json" > "$WORK/missing.json"
problems="$(schema_problems "$COMMITTED" "$WORK/missing.json")"
expect_line "a removed definition is missing" "missing definition: httpChaosProfile" "$problems"
expect_line "its \$ref dangles" "dangling \$ref: #/definitions/httpChaosProfile" "$problems"
expect_eq "nothing else is reported" "2" "$(wc -l <<<"$problems" | tr -d ' ')"
jq 'del(.definitions["draft-07"].definitions.nonNegativeInteger)' "$OUT/expectation.json" > "$WORK/subschema.json"
expect_eq "inside the draft-07 subschema a \$ref resolves against the subschema, not the root" \
  "dangling \$ref: #/definitions/nonNegativeInteger (in urn:mockserver:schema:draft-07)" \
  "$(schema_problems "$COMMITTED" "$WORK/subschema.json")"
jq '.properties.extra = {"oneOf": [{"$ref": "#/definitions/nope"}]}' "$OUT/expectation.json" > "$WORK/in-array.json"
expect_eq "a \$ref inside an array is checked" "dangling \$ref: #/definitions/nope" \
  "$(schema_problems "$COMMITTED" "$WORK/in-array.json")"
jq '.["$ref"] = "#/definitions/nope"' "$COMMITTED" > "$WORK/root-ref.json"
expect_eq "a \$ref on the root is checked" "dangling \$ref: #/definitions/nope" \
  "$(schema_problems "$COMMITTED" "$WORK/root-ref.json")"
jq '.properties.extra = {"$id": "#foo", "type": "string"}' "$OUT/expectation.json" > "$WORK/fragment-id.json"
expect_eq "a fragment-only \$id is reported" "fragment-only \$id: #foo" \
  "$(schema_problems "$COMMITTED" "$WORK/fragment-id.json")"
jq '.properties.extra = {"$id": "urn:x", "$ref": "#/definitions/httpChaosProfile"}' "$OUT/expectation.json" > "$WORK/id-and-ref.json"
expect_eq "an \$id beside a \$ref is reported" "\$id beside a \$ref, which draft-07 ignores: urn:x" \
  "$(schema_problems "$COMMITTED" "$WORK/id-and-ref.json")"
jq '.properties.extra = {"$ref": "#/properties/nope/0"}' "$OUT/expectation.json" > "$WORK/pointer.json"
expect_eq "a pointer into nothing dangles" "dangling \$ref: #/properties/nope/0" \
  "$(schema_problems "$COMMITTED" "$WORK/pointer.json")"
jq '.properties.extra = {"$ref": "#/definitions/stringOrJsonSchema/oneOf/1"}' "$OUT/expectation.json" > "$WORK/array.json"
expect_eq "a pointer through an array index resolves" "" "$(schema_problems "$COMMITTED" "$WORK/array.json")"
jq '.properties.extra = {"$ref": "other.json#/x"}' "$OUT/expectation.json" > "$WORK/external.json"
expect_eq "a non-local \$ref counts as dangling" "dangling \$ref: other.json#/x" \
  "$(schema_problems "$COMMITTED" "$WORK/external.json")"
jq '.definitions["draft-07"]["$id"] = "http://json-schema.org/draft-07/schema#"' "$OUT/expectation.json" > "$WORK/official-id.json"
expect_eq "the official meta-schema id is reported" \
  "\$id taken from a JSON Schema meta-schema: http://json-schema.org/draft-07/schema#" \
  "$(schema_problems "$COMMITTED" "$WORK/official-id.json")"
expect_eq "the committed copy embeds no meta-schema id" "" "$(schema_problems "$COMMITTED" "$COMMITTED")"
expect_eq "a wrong \$id is reported" \
  "wrong \$id: https://www.mock-server.com/schema/expectation.json (expected https://www.mock-server.com/schema/$VERSION/expectation.json)" \
  "$(schema_problems "$COMMITTED" "$OUT/expectation.json" "https://www.mock-server.com/schema/$VERSION/expectation.json")"
printf '<html>403</html>' > "$WORK/html.json"
expect_eq "a non-JSON body is reported" "not valid JSON: $WORK/html.json" "$(schema_problems "$COMMITTED" "$WORK/html.json")"
echo '{"definitions": {}}' > "$WORK/empty-committed.json"
expect_line "an empty committed copy fails closed" "committed schema has no definitions" \
  "$(schema_problems "$WORK/empty-committed.json" "$OUT/expectation.json")"

echo "--- published_schema_problems fetches what verify.sh checks"
ID="https://www.mock-server.com/schema/expectation.json"
expect_eq "file:// good schema" "" "$(published_schema_problems "file://$OUT/expectation.json" "$COMMITTED" "$ID")"
expect_line "file:// broken schema" "missing definition: httpChaosProfile" \
  "$(published_schema_problems "file://$WORK/missing.json" "$COMMITTED" "$ID")"
expect_eq "file:// absent" "could not fetch file://$WORK/absent.json" \
  "$(published_schema_problems "file://$WORK/absent.json" "$COMMITTED" "$ID")"

echo "--- verify.sh's check_schema fails the release on a bad schema (the real function, over file://)"
check_schema_def="$(sed -n '/^check_schema() {$/,/^}$/p' "$VERIFY")"
defines="$(grep -c '^check_schema() {$' <<<"$check_schema_def" || true)"
expect_eq "verify.sh defines check_schema" "1" "$defines"
run_check_schema() { # url -> "<number of HARD_FAILS> <their labels>"
  (
    HARD_FAILS=()
    [[ "$defines" == "1" ]] && eval "$check_schema_def"
    check_schema "the label" "$1" "$COMMITTED" "$ID" >/dev/null 2>&1
    echo "${#HARD_FAILS[@]} ${HARD_FAILS[*]:-}"
  )
}
expect_eq "a broken schema adds its label to HARD_FAILS" "1 the label" "$(run_check_schema "file://$WORK/missing.json")"
expect_eq "an absent schema adds it too" "1 the label" "$(run_check_schema "file://$WORK/absent.json")"
expect_eq "the published schema adds nothing" "0 " "$(run_check_schema "file://$OUT/expectation.json")"

if ! command -v python3 >/dev/null 2>&1; then
  if [[ -n "${BUILDKITE:-}" ]]; then
    fail "python3 is missing, so the http:// checks cannot run"
  else
    echo "  SKIP http:// checks: python3 is missing"
  fi
else
  PORT="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1]); s.close()')"
  python3 -m http.server "$PORT" --bind 127.0.0.1 --directory "$WORK" >/dev/null 2>&1 &
  SERVER_PID=$!
  cp "$OUT/expectation.json" "$WORK/good.json"
  for _ in $(seq 1 50); do
    curl -fsS -o /dev/null "http://127.0.0.1:$PORT/good.json" 2>/dev/null && break
    sleep 0.1
  done
  expect_eq "http:// good schema" "" "$(published_schema_problems "http://127.0.0.1:$PORT/good.json" "$COMMITTED" "$ID")"
  expect_line "http:// broken schema" "dangling \$ref: #/definitions/httpChaosProfile" \
    "$(published_schema_problems "http://127.0.0.1:$PORT/missing.json" "$COMMITTED" "$ID")"
  expect_eq "http:// 404" "could not fetch http://127.0.0.1:$PORT/absent.json" \
    "$(published_schema_problems "http://127.0.0.1:$PORT/absent.json" "$COMMITTED" "$ID")"
fi

echo ""
if [[ "$failures" -gt 0 ]]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
completed=true
echo "All schema publish checks passed"
