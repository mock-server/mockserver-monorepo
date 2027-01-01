#!/usr/bin/env bash
# Run the agent eval with one command: start MockServer in Docker, install the
# pinned Python client into a local virtualenv, run eval_agent.py, then stop
# the container. Arguments are passed to eval_agent.py (e.g. --runs 20).
# Set MOCKSERVER_PORT (and MOCKSERVER_HOST, default localhost) to use a MockServer
# that is already running; the eval then refuses to reset it unless you also pass
# --reset-server.
set -euo pipefail
cd "$(dirname "$0")"

# The image matches the client version pinned in requirements.txt.
VERSION="$(sed -n 's/^mockserver-client==\([^ \\]*\).*/\1/p' requirements.txt)"
IMAGE="${MOCKSERVER_IMAGE:-mockserver/mockserver:$VERSION}"
ARGS=()

if [ -z "${MOCKSERVER_PORT:-}" ]; then
  CONTAINER="mockserver-agent-eval-$$"
  docker run -d --rm --name "$CONTAINER" -p 127.0.0.1::1080 "$IMAGE" >/dev/null
  trap 'docker rm -f "$CONTAINER" >/dev/null 2>&1 || true' EXIT
  MOCKSERVER_HOST=localhost
  MOCKSERVER_PORT="$(docker port "$CONTAINER" 1080/tcp | head -1 | sed 's/.*://')"
  export MOCKSERVER_HOST MOCKSERVER_PORT
  ARGS=(--reset-server)  # this script started the server, so the eval may reset it
fi

MOCKSERVER_HOST="${MOCKSERVER_HOST:-localhost}"
echo "waiting for MockServer on port $MOCKSERVER_PORT"
ready=false
for _ in $(seq 1 60); do
  if curl -sf -o /dev/null -X PUT "http://$MOCKSERVER_HOST:$MOCKSERVER_PORT/mockserver/status"; then
    ready=true
    break
  fi
  sleep 1
done
if [ "$ready" != true ]; then
  echo "MockServer did not answer at $MOCKSERVER_HOST:$MOCKSERVER_PORT within 60 seconds" >&2
  exit 1
fi

[ -x .venv/bin/python ] || python3 -m venv .venv
.venv/bin/pip install --quiet --disable-pip-version-check --require-hashes -r requirements.txt

.venv/bin/python eval_agent.py ${ARGS[@]+"${ARGS[@]}"} "$@"
