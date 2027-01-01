#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
NETWORK_NAME="mockserver-python-$$"
MOCKSERVER_NAME="mockserver-python-server-$$"

# Build a local MockServer image from the current checkout so integration
# tests run against HEAD, not the stale :snapshot image on Docker Hub.
# shellcheck source=../build-local-mockserver-image.sh
source "$SCRIPT_DIR/../build-local-mockserver-image.sh"

cleanup() {
  docker rm -f "$MOCKSERVER_NAME" "${MOCKSERVER_NAME}-tls" "${MOCKSERVER_NAME}-mtls" "${MOCKSERVER_NAME}-model" 2>/dev/null || true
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
  -i python:3.12 \
  -w /build/mockserver-client-python \
  --cache pip \
  -e "MOCKSERVER_HOST=$MOCKSERVER_NAME" \
  -e "MOCKSERVER_PORT=1080" \
  -e "MOCKSERVER_TLS_URL=$MOCKSERVER_TLS_URL" \
  -e "MOCKSERVER_MTLS_URL=$MOCKSERVER_MTLS_URL" \
  -e "MOCKSERVER_REQUIRE_SERVER=true" \
  --network "$NETWORK_NAME" \
  -- bash -c 'pip install -e ".[dev]" && python -m pytest -m integration -v --junitxml=test-reports/integration.xml'

# The agent eval example resets the server, so it runs after the tests. A second
# MockServer stands in for a live model to test the example's --model-url mode. Its
# hash-pinned requirements.txt is installed as run.sh does, then the HEAD client over it.
docker run -d --name "${MOCKSERVER_NAME}-model" --network "$NETWORK_NAME" "$MOCKSERVER_IMAGE"
"$SCRIPT_DIR/../run-in-docker.sh" \
  -i python:3.12 \
  -w /build/examples/python/agent_eval \
  --cache pip \
  -e "MOCKSERVER_HOST=$MOCKSERVER_NAME" \
  -e "MOCKSERVER_PORT=1080" \
  --network "$NETWORK_NAME" \
  -- bash -c "pip install -q --require-hashes -r requirements.txt && pip install -q -e /build/mockserver-client-python && python check_example.py --reset-server --standin-host ${MOCKSERVER_NAME}-model"
