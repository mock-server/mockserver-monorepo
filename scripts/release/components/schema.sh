#!/usr/bin/env bash
# Publish the expectation JSON Schema to S3: the committed copies under
# jekyll-www.mock-server.com/schema/ (the server's own schema, kept in step by
# PublishedExpectationSchemaSyncTest), each with $schema and $id set for where it
# is served: /schema/, /schema/latest/ and /schema/$RELEASE_VERSION/.
#
# Dry-run: build + validate the files locally, skip the S3 upload.

set -euo pipefail
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$SCRIPT_DIR/_lib.sh"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) DRY_RUN=true; shift ;;
    --execute) DRY_RUN=false; shift ;;
    -h|--help) echo "Usage: $0 [--dry-run|--execute]"; exit 0 ;;
    *) log_error "Unknown arg: $1"; exit 2 ;;
  esac
done

require_cmd jq
require_release_inputs
skip_unless_release_type "schema" full,post-maven

log_step "Publish JSON Schema $RELEASE_VERSION (dry-run=$DRY_RUN)"
sync_to_origin_master

OUTPUT_DIR="$REPO_ROOT/.tmp/schema"
rm -rf "$OUTPUT_DIR"; mkdir -p "$OUTPUT_DIR"

log_info "Build schemas from $EXPECTATION_SCHEMA_DIR"
problems=0
while IFS= read -r location; do
  mkdir -p "$OUTPUT_DIR/$location"
  for file in "${EXPECTATION_SCHEMA_FILES[@]}"; do
    committed="$EXPECTATION_SCHEMA_DIR/$file"
    [[ -f "$committed" ]] || { log_error "Missing committed schema: $committed"; exit 1; }
    id="$EXPECTATION_SCHEMA_BASE_URL/$location$file"
    output="$OUTPUT_DIR/$location$file"
    schema_at_location "$committed" "$id" > "$output"
    found="$(schema_problems "$committed" "$output" "$id")"
    if [[ -n "$found" ]]; then
      log_error "  $location$file:"
      sed 's/^/      /' <<<"$found" >&2
      problems=$((problems + 1))
    else
      log_info "  $location$file: $(jq '.definitions | length' "$output") definitions, every \$ref resolves, \$id $id"
    fi
  done
done < <(expectation_schema_locations "$RELEASE_VERSION")
[[ "$problems" -eq 0 ]] || { log_error "$problems schema file(s) failed validation; nothing uploaded"; exit 1; }

if is_dry_run; then
  log_dry "skip: aws s3 sync of schemas + CloudFront invalidation of /schema/*"
  log_info "Built: $OUTPUT_DIR/"
else
  [[ -n "${WEBSITE_BUCKET:-}" ]] || { log_error "WEBSITE_BUCKET not set"; exit 1; }
  [[ -n "${DISTRIBUTION_ID:-}" ]] || { log_error "DISTRIBUTION_ID not set — versioned-site.sh should have populated it"; exit 1; }
  assume_website_role
  # No --delete: /schema/<version>/ of earlier releases stays published.
  aws s3 sync "$OUTPUT_DIR/" "s3://$WEBSITE_BUCKET/schema/" \
    --content-type "application/schema+json" \
    --cache-control "public, max-age=86400"
  # website.sh invalidates /* in parallel; this one runs after the upload, so no
  # edge keeps serving the previous schema for the max-age above.
  aws cloudfront create-invalidation \
    --distribution-id "$DISTRIBUTION_ID" \
    --paths "/schema/*"
fi

log_info "Schema publish complete"
