#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NETWORK_NAME="mockserver-ruby-$$"
MOCKSERVER_NAME="mockserver-ruby-server-$$"

# Build a local MockServer image from the current checkout so integration
# tests run against HEAD, not the stale :snapshot image on Docker Hub.
# shellcheck source=../build-local-mockserver-image.sh
source "$SCRIPT_DIR/../build-local-mockserver-image.sh"

cleanup() {
  docker rm -f "$MOCKSERVER_NAME" "${MOCKSERVER_NAME}-tls" "${MOCKSERVER_NAME}-mtls" 2>/dev/null || true
  docker network rm "$NETWORK_NAME" 2>/dev/null || true
}
trap cleanup EXIT

docker network create "$NETWORK_NAME"

docker run -d \
  --name "$MOCKSERVER_NAME" \
  --network "$NETWORK_NAME" \
  -e "MOCKSERVER_ATTEMPT_TO_PROXY_IF_NO_MATCHING_EXPECTATION=false" \
  "$MOCKSERVER_IMAGE"

# shellcheck source=../with-tls-mockservers.sh
source "$SCRIPT_DIR/../with-tls-mockservers.sh" "$NETWORK_NAME" "$MOCKSERVER_NAME"

"$SCRIPT_DIR/../run-in-docker.sh" \
  -i ruby:3.3 \
  -w /build/mockserver-client-ruby \
  --cache bundler \
  -e "MOCKSERVER_HOST=$MOCKSERVER_NAME" \
  -e "MOCKSERVER_PORT=1080" \
  -e "MOCKSERVER_TLS_URL=$MOCKSERVER_TLS_URL" \
  -e "MOCKSERVER_MTLS_URL=$MOCKSERVER_MTLS_URL" \
  -e "MOCKSERVER_REQUIRE_SERVER=true" \
  --network "$NETWORK_NAME" \
  -- bash -c 'bundle install && bundle exec rspec --tag integration -f documentation --format RspecJunitFormatter --out test-reports/integration.xml'
