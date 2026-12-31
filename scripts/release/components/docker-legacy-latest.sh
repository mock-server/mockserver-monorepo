#!/usr/bin/env bash
# Point the deprecated jamesdbloom/mockserver:latest at the index this release published
# as mockserver/mockserver:latest: a copy by digest (no rebuild), then a digest check. No
# other jamesdbloom/mockserver tag is touched; a re-run is a no-op once the digests match.
# Runs after the Docker step and soft-fails in the pipeline: a failure exits 1 but cannot
# stop a release whose real images are already published. See docs/infrastructure/docker.md.
# Dry-run: print the plan only.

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

require_cmd docker
require_release_inputs
skip_unless_release_type "docker-legacy-latest" full,post-maven,docker-only

SOURCE_REPO="mockserver/mockserver"
LEGACY_REF="jamesdbloom/mockserver:latest"

log_step "Point $LEGACY_REF at $SOURCE_REPO:latest ($RELEASE_VERSION, dry-run=$DRY_RUN)"

if is_dry_run; then
  log_dry "skip: copy the $SOURCE_REPO:latest index to $LEGACY_REF by digest, then compare digests"
  exit 0
fi

# Sets the variable named $1 to the index digest of $2 (stdout stays free of retry's logging).
resolve_digest() {
  local d
  d="$(image_index_digest "$2")" || return 1
  printf -v "$1" '%s' "$d"
}

legacy_matches_source() {
  local d
  d="$(image_index_digest "$LEGACY_REF")" || return 1
  [[ "$d" == "$SOURCE_DIGEST" ]] || { echo "$LEGACY_REF is $d, expected $SOURCE_DIGEST" >&2; return 1; }
}

DOCKERHUB_SECRET_ID="mockserver-release/dockerhub" "$REPO_ROOT/.buildkite/scripts/docker-login.sh"

SOURCE_DIGEST="" RELEASE_DIGEST=""
retry 3 5 -- resolve_digest SOURCE_DIGEST "$SOURCE_REPO:latest" \
  || { log_error "could not resolve the digest of $SOURCE_REPO:latest"; exit 1; }
retry 3 5 -- resolve_digest RELEASE_DIGEST "$SOURCE_REPO:$RELEASE_VERSION" \
  || { log_error "could not resolve the digest of $SOURCE_REPO:$RELEASE_VERSION"; exit 1; }
# Only ever copy the image this release published: a retry after a later release must not
# move the legacy tag backwards.
if [[ "$SOURCE_DIGEST" != "$RELEASE_DIGEST" ]]; then
  log_error "$SOURCE_REPO:latest is $SOURCE_DIGEST, not the $RELEASE_VERSION image ($RELEASE_DIGEST); not moving $LEGACY_REF"
  exit 1
fi
log_info "$SOURCE_REPO:latest = $SOURCE_REPO:$RELEASE_VERSION = $SOURCE_DIGEST"

if legacy_matches_source 2>/dev/null; then
  log_info "$LEGACY_REF already serves $SOURCE_DIGEST; nothing to do"
  exit 0
fi

log_info "Copying $SOURCE_REPO@$SOURCE_DIGEST to $LEGACY_REF"
if ! retry 3 5 -- docker buildx imagetools create --tag "$LEGACY_REF" "$SOURCE_REPO@$SOURCE_DIGEST"; then
  log_error "could not push $LEGACY_REF; check that the mockserver-release/dockerhub account can push to jamesdbloom/mockserver (scripts/release/check-release-credentials.sh)"
  exit 1
fi

if ! retry 3 5 -- legacy_matches_source; then
  log_error "$LEGACY_REF does not serve $SOURCE_DIGEST after the copy"
  exit 1
fi
log_info "$LEGACY_REF now serves $SOURCE_DIGEST, the same index as $SOURCE_REPO:latest"
