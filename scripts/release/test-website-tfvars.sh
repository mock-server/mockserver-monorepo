#!/usr/bin/env bash
# Tests the website Terraform variable split that versioned-site.sh relies on:
# website_tfvars_env_from_json in _lib.sh (the account-tfvars secret -> TF_VAR_*), its
# wiring into versioned-site.sh's tf(), and
# the committed terraform/website/sites.auto.tfvars that the release edits with sed.
# No AWS, no network, no Docker.
#
#   ./scripts/release/test-website-tfvars.sh
#   SITES_TFVARS_UNDER_TEST=<file> ./scripts/release/test-website-tfvars.sh   # check another file
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source-path=SCRIPTDIR source=_lib.sh
source "$SCRIPT_DIR/_lib.sh"

completed=false
# A parse error can end the script with status 0 under bash 3.2 (macOS), so a run that
# stops before the last line fails here.
cleanup() {
  local rc=$?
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

VALID='{"zone_id":"ZONE","acm_certificate_arn":"arn:x:y/z=1 \"q\"","build_account_agent_role_arn":"R1","build_account_default_role_arn":"R2","mcp_dns_public_key":"K+/="}'
# Runs the converter on $1; prints "rc=<n>" then one arg per line.
convert() {
  local rc=0
  website_tfvars_env_from_json "$1" >/dev/null 2>&1 || rc=$?
  echo "rc=$rc"
  printf '%s\n' "${TFVARS_SECRET_ENV[@]+"${TFVARS_SECRET_ENV[@]}"}"
}
# $1 with key $2 set to the JSON value $3 (or deleted when $3 is "del").
with_key() {
  if [[ "$3" == del ]]; then jq -c --arg k "$2" 'del(.[$k])' <<<"$1"; else jq -c --arg k "$2" --argjson v "$3" '.[$k] = $v' <<<"$1"; fi
}

echo "--- website_tfvars_env_from_json turns each key into a --secret-env TF_VAR_ pair"
expect_eq "every required key, sorted, values kept byte for byte" \
  "$(printf '%s\n' "rc=0" \
    "--secret-env" "TF_VAR_acm_certificate_arn=arn:x:y/z=1 \"q\"" \
    "--secret-env" "TF_VAR_build_account_agent_role_arn=R1" \
    "--secret-env" "TF_VAR_build_account_default_role_arn=R2" \
    "--secret-env" "TF_VAR_mcp_dns_public_key=K+/=" \
    "--secret-env" "TF_VAR_zone_id=ZONE")" \
  "$(convert "$VALID")"
expect_eq "the optional domain key is passed too" "rc=0 12" \
  "$(out=$(convert "$(with_key "$VALID" domain '"example.com"')"); echo "$(head -1 <<<"$out") $(($(wc -l <<<"$out") - 1))")"

echo "--- it fails closed on a secret the release cannot use"
expect_eq "not JSON" "rc=1" "$(convert 'zone_id = "ZONE"')"
expect_eq "two concatenated JSON objects" "rc=1" "$(convert "$VALID $VALID")"
expect_eq "empty object" "rc=1" "$(convert '{}')"
expect_eq "array" "rc=1" "$(convert '["ZONE"]')"
expect_eq "object value" "rc=1" "$(convert "$(with_key "$VALID" domain '{"a":"b"}')")"
expect_eq "number value" "rc=1" "$(convert "$(with_key "$VALID" zone_id 1)")"
for key in "${WEBSITE_TFVARS_REQUIRED[@]}"; do
  expect_eq "missing required key $key" "rc=1" "$(convert "$(with_key "$VALID" "$key" del)")"
  expect_eq "empty required key $key" "rc=1" "$(convert "$(with_key "$VALID" "$key" '""')")"
done
expect_eq "empty optional key domain" "rc=1" "$(convert "$(with_key "$VALID" domain '""')")"
expect_eq "misspelt key" "rc=1" "$(convert "$(with_key "$(with_key "$VALID" mcp_dns_public_key del)" mcp_dns_publickey '"K"')")"
for key in sites latest_version website_role_arn role_external_id cloudfront_price_class; do
  expect_eq "unknown key $key" "rc=1" "$(convert "$(with_key "$VALID" "$key" '"x"')")"
done
expect_eq "key that is not a variable name" "rc=1" "$(convert "$(with_key "$VALID" Zone-Id '"x"')")"
expect_eq "a failed call leaves no pairs from an earlier call" "rc=1" \
  "$(website_tfvars_env_from_json "$VALID" >/dev/null 2>&1; convert '{}')"

echo "--- problems name keys, never values"
bad=$(with_key "$(with_key "$(with_key "$VALID" zone_id '""')" latest_version '"SENTINEL-VALUE"')" acm_certificate_arn '"SENTINEL-VALUE"')
err=$(website_tfvars_env_from_json "$bad" 2>&1 >/dev/null || true)
if grep -q "SENTINEL-VALUE" <<<"$err"; then fail "error output contains a secret value"; else pass "no value in: $(tr '\n' ' ' <<<"$err")"; fi
expect_eq "one line per problem" "$(printf '%s\n' "unknown key latest_version" "empty value for zone_id")" "$(website_tfvars_problems "$bad")"

echo "--- versioned-site.sh passes the loaded secret to terraform (tf -> in_docker)"
VS="$SCRIPT_DIR/components/versioned-site.sh"
fns=$(awk '/^(tf|load_account_tfvars)\(\) \{$/{on=1} on{print} on&&/^}$/{on=0}' "$VS")
expect_eq "found tf and load_account_tfvars in versioned-site.sh" "2" "$(grep -cE '^(tf|load_account_tfvars)\(\) \{$' <<<"$fns")"
captured=$(
  STUB_SECRET="$VALID"
  aws() {
    case "$1 $2" in
      ("configure export-credentials") echo "export AWS_ACCESS_KEY_ID=STUBKEY" ;;
      ("secretsmanager get-secret-value") printf '%s' "$STUB_SECRET" ;;
      (*) return 1 ;;
    esac
  }
  in_docker() { printf '%s\n' "$@"; }
  # shellcheck disable=SC2034  # read by the eval'd tf and load_account_tfvars
  TERRAFORM_IMAGE=stub-image WEBSITE_ROLE_ARN=stub-role ROLE_EXTERNAL_ID=""
  # shellcheck disable=SC2034
  ACCOUNT_TFVARS_SECRET="$WEBSITE_TFVARS_SECRET" ACCOUNT_TFVARS_ENV=()
  eval "$fns"
  load_account_tfvars >/dev/null 2>&1
  tf -chdir=/build/terraform/website plan
)
for key in "${WEBSITE_TFVARS_REQUIRED[@]}"; do
  prev=$(awk -v k="TF_VAR_${key}=" 'index($0, k) == 1 && length($0) > length(k) {print p; exit} {p = $0}' <<<"$captured")
  if [[ "$prev" == "--secret-env" ]]; then
    pass "TF_VAR_$key reaches in_docker as --secret-env"
  else
    fail "TF_VAR_$key does not reach in_docker as --secret-env"
  fi
done
expect_eq "the terraform command follows --" "-- -chdir=/build/terraform/website plan" "$(grep -A2 -xF -- "--" <<<"$captured" | tr '\n' ' ' | sed 's/ $//')"
call_line=$(grep -nxF 'load_account_tfvars' "$VS" | head -1 | cut -d: -f1 || true)
init_line=$(grep -nE '^tf .* init( |$)' "$VS" | head -1 | cut -d: -f1 || true)
if [[ -n "$call_line" && -n "$init_line" && "$call_line" -lt "$init_line" ]]; then
  pass "versioned-site.sh calls load_account_tfvars before tf ... init"
else
  fail "versioned-site.sh does not call load_account_tfvars before tf ... init"
fi
# shellcheck disable=SC2034
if ( aws() { return 1; }; in_docker() { :; }; log_error() { :; }; ACCOUNT_TFVARS_SECRET=x ACCOUNT_TFVARS_ENV=(); eval "$fns"; load_account_tfvars ) >/dev/null 2>&1; then
  fail "load_account_tfvars continued after the secret read failed"
else
  pass "load_account_tfvars exits when the secret read fails"
fi

echo "--- the release credential preflight probes the secret the same way"
CRED="$SCRIPT_DIR/check-release-credentials.sh"
expect_eq "website-tfvars is a required preflight credential" "1" \
  "$(grep -cxF '  "mockserver-release/website-tfvars|1|probe_website_tfvars|Versioned site Terraform account values"' "$CRED")"
probe=$(awk '/^probe_website_tfvars\(\) \{$/{on=1} on{print} on&&/^}$/{on=0}' "$CRED")
verdict() { ( eval "$probe"; out=$(probe_website_tfvars "$1"); printf '%s' "${out%%$'\t'*}"; [[ "$out" != *SENTINEL* ]] || printf ' LEAKED' ); }
expect_eq "preflight: usable secret" "VALID(SHAPE)" "$(verdict "$VALID")"
expect_eq "preflight: missing key" "MALFORMED" "$(verdict "$(with_key "$VALID" mcp_dns_public_key del)")"
expect_eq "preflight: unknown key, no value in the note" "MALFORMED" "$(verdict "$(with_key "$VALID" zone_idd '"SENTINEL"')")"
expect_eq "preflight: empty required key" "MALFORMED" "$(verdict "$(with_key "$VALID" zone_id '""')")"

echo "--- the committed sites.auto.tfvars has the shape versioned-site.sh edits"
SITES="${SITES_TFVARS_UNDER_TEST:-$REPO_ROOT/terraform/website/sites.auto.tfvars}"
if [[ ! -f "$SITES" ]]; then
  fail "$SITES does not exist"
else
  expect_eq "one latest_version line" "1" "$(grep -cE '^latest_version[[:space:]]*=' "$SITES" || true)"
  expect_eq "one sites map" "1" "$(grep -cE '^sites[[:space:]]*=[[:space:]]*\{' "$SITES" || true)"
  # versioned-site.sh appends a new site before every line that is only "}".
  expect_eq "exactly one line that is only a closing brace" "1" "$(grep -cE '^}$' "$SITES" || true)"
  latest=$(sed -nE 's/^latest_version[[:space:]]*=[[:space:]]*"([^"]*)".*/\1/p' "$SITES")
  if [[ -n "$latest" ]] && grep -qE "^[[:space:]]+\"${latest}\"[[:space:]]*=" "$SITES"; then
    pass "latest_version ($latest) is a key of sites"
  else
    fail "latest_version is not a key of sites"
  fi
  expect_eq "no 12-digit number anywhere, comments included (account IDs belong in the secret)" "0" \
    "$(grep -cE '[0-9]{12}' "$SITES" || true)"
  extra=$(grep -vE '^[[:space:]]*(#|$)|^latest_version[[:space:]]*=|^sites[[:space:]]*=[[:space:]]*\{|^[[:space:]]+"[0-9a-z-]+"[[:space:]]*=[[:space:]]*\{[[:space:]]*bucket_name[[:space:]]*=[[:space:]]*"[a-z0-9.-]+"[[:space:]]*\}$|^}$' "$SITES" || true)
  expect_eq "nothing but latest_version and site entries (account values live in the secret)" "" "$extra"
fi

if [[ -z "${SITES_TFVARS_UNDER_TEST:-}" ]]; then
  echo "--- the account-specific terraform.tfvars is not committed"
  if git -C "$REPO_ROOT" ls-files --error-unmatch terraform/website/terraform.tfvars >/dev/null 2>&1; then
    fail "terraform/website/terraform.tfvars is tracked"
  else
    pass "terraform/website/terraform.tfvars is not tracked"
  fi
  if git -C "$REPO_ROOT" check-ignore -q terraform/website/terraform.tfvars; then
    pass "terraform/website/terraform.tfvars is ignored"
  else
    fail "terraform/website/terraform.tfvars is not ignored"
  fi
  if git -C "$REPO_ROOT" check-ignore -q terraform/website/terraform.tfvars.tmp123; then
    pass "a leftover terraform.tfvars.* temp file is ignored"
  else
    fail "a leftover terraform.tfvars.* temp file is not ignored"
  fi
  if git -C "$REPO_ROOT" check-ignore -q terraform/website/terraform.tfvars.example; then
    fail "terraform/website/terraform.tfvars.example is ignored"
  else
    pass "terraform/website/terraform.tfvars.example is not ignored"
  fi
  if git -C "$REPO_ROOT" check-ignore -q terraform/website/sites.auto.tfvars; then
    fail "terraform/website/sites.auto.tfvars is ignored"
  else
    pass "terraform/website/sites.auto.tfvars is not ignored"
  fi
fi

completed=true
if [[ "$failures" -gt 0 ]]; then
  echo "$failures check(s) failed" >&2
  exit 1
fi
echo "all checks passed"
