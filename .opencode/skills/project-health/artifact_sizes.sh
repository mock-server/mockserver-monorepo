#!/usr/bin/env bash
# project-health: print "<artifact> <bytes>" for a release's shaded jars and linux/amd64 images,
# or for the :snapshot images. Only sizes leave this script; one it cannot read prints
# "could-not-check". Run: bash artifact_sizes.sh X.Y.Z|snapshot
set -uo pipefail
v=${1:-}
num() { [[ $1 =~ ^[0-9]+$ ]] && echo "$1" || echo could-not-check; }
image_size() {
  local d n=""
  d=$(docker buildx imagetools inspect "$1" --raw 2>/dev/null \
      | jq -r '[.manifests[]?|select(.platform.os=="linux" and .platform.architecture=="amd64")|.digest][0] // empty')
  [[ $d =~ ^sha256:[0-9a-f]{64}$ ]] && n=$(docker buildx imagetools inspect "${1%%:*}@$d" --raw 2>/dev/null | jq '[.layers[].size]|add')
  echo "$1 $(num "$n")"
}

if [[ $v == snapshot ]]; then
  for tag in mockserver/mockserver:snapshot mockserver/mockserver:snapshot-graaljs mockserver/mockserver:snapshot-clustered \
             mockserver/mockserver:snapshot-http3 mockserver/mockserver-webhook:snapshot; do
    image_size "$tag"
  done
  exit 0
fi
[[ $v =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "usage: artifact_sizes.sh X.Y.Z|snapshot" >&2; exit 2; }

central=https://repo1.maven.org/maven2/org/mock-server
for jar in "mockserver-netty/$v/mockserver-netty-$v-jar-with-dependencies.jar" \
           "mockserver-netty-no-dependencies/$v/mockserver-netty-no-dependencies-$v.jar" \
           "mockserver-k8s-webhook/$v/mockserver-k8s-webhook-$v-jar-with-dependencies.jar"; do
  n=$(curl -sfI --max-time 20 "$central/$jar" | tr -d '\r' | awk -F': ' 'tolower($1)=="content-length"{print $2}')
  echo "${jar##*/} $(num "$n")"
done

for tag in "mockserver/mockserver:$v" "mockserver/mockserver:$v-graaljs" "mockserver/mockserver:$v-aot" \
           "mockserver/mockserver:clustered-$v" "mockserver/mockserver:$v-http3" "mockserver/mockserver-webhook:$v"; do
  image_size "$tag"
done
