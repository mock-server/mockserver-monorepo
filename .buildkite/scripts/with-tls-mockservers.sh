#!/usr/bin/env bash
# ──────────────────────────────────────────────────────────────────────
# Start the two TLS MockServers the client TLS live tests need, on an
# existing Docker network, and export their URLs. Both use the CA in
# test-fixtures/tls; the second also requires a client certificate signed
# by it.
#
# Usage (after build-local-mockserver-image.sh has set $MOCKSERVER_IMAGE):
#   source .buildkite/scripts/with-tls-mockservers.sh <network> <name-prefix>
#   # afterwards:
#   #   $MOCKSERVER_TLS_NAME  / $MOCKSERVER_TLS_URL   — https://<prefix>-tls:1080
#   #   $MOCKSERVER_MTLS_NAME / $MOCKSERVER_MTLS_URL  — https://<prefix>-mtls:1080
#
# It registers no trap: the caller's EXIT cleanup must remove both
# containers before the network.
# ──────────────────────────────────────────────────────────────────────
set -euo pipefail

_WTM_NETWORK="$1"
_WTM_PREFIX="$2"
_WTM_TLS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)/test-fixtures/tls"

MOCKSERVER_TLS_NAME="${_WTM_PREFIX}-tls"
MOCKSERVER_MTLS_NAME="${_WTM_PREFIX}-mtls"

_wtm_start() {
  local name="$1"
  shift
  docker run -d \
    --name "$name" \
    --network "$_WTM_NETWORK" \
    --memory 512m \
    -v "$_WTM_TLS_DIR:/tls:ro" \
    -e "MOCKSERVER_ATTEMPT_TO_PROXY_IF_NO_MATCHING_EXPECTATION=false" \
    -e "MOCKSERVER_CERTIFICATE_AUTHORITY_X509_CERTIFICATE=/tls/ca.pem" \
    -e "MOCKSERVER_CERTIFICATE_AUTHORITY_PRIVATE_KEY=/tls/ca-key-pkcs8.pem" \
    -e "MOCKSERVER_SSL_SUBJECT_ALTERNATIVE_NAME_DOMAINS=$name,localhost" \
    "$@" \
    "$MOCKSERVER_IMAGE" >/dev/null
}

_wtm_start "$MOCKSERVER_TLS_NAME"
_wtm_start "$MOCKSERVER_MTLS_NAME" \
  -e "MOCKSERVER_TLS_MUTUAL_AUTHENTICATION_REQUIRED=true" \
  -e "MOCKSERVER_TLS_MUTUAL_AUTHENTICATION_CERTIFICATE_CHAIN=/tls/ca.pem"

echo "--- :hourglass: Waiting for the TLS MockServers to become healthy..."
for _wtm_name in "$MOCKSERVER_TLS_NAME" "$MOCKSERVER_MTLS_NAME"; do
  _wtm_deadline=$((SECONDS + 120))
  _wtm_status="unknown"
  while [ $SECONDS -lt $_wtm_deadline ]; do
    _wtm_status=$(docker inspect -f '{{.State.Health.Status}}' "$_wtm_name" 2>/dev/null || echo "unknown")
    case "$_wtm_status" in
      healthy|unhealthy) break ;;
    esac
    sleep 2
  done
  if [ "$_wtm_status" != "healthy" ]; then
    echo "+++ :bangbang: $_wtm_name failed to become healthy (status: ${_wtm_status})" >&2
    docker logs "$_wtm_name" >&2 || true
    exit 1
  fi
done

MOCKSERVER_TLS_URL="https://${MOCKSERVER_TLS_NAME}:1080"
MOCKSERVER_MTLS_URL="https://${MOCKSERVER_MTLS_NAME}:1080"
echo "--- :lock: TLS MockServers ready at ${MOCKSERVER_TLS_URL} and ${MOCKSERVER_MTLS_URL}"

export MOCKSERVER_TLS_NAME MOCKSERVER_MTLS_NAME MOCKSERVER_TLS_URL MOCKSERVER_MTLS_URL
