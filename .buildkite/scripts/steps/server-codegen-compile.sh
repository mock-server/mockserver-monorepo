#!/usr/bin/env bash
# CI gate: compile or syntax-check the client code the SERVER generates
# (retrieve?format=java|javascript|python|ruby|php|go|rust|csharp, and curl).
# ServerCodegenSampleEmitter (mockserver-core test sources) writes the code for
# the golden corpus and test-fixtures/expectations; each language's toolchain
# then checks it. Java, Go, Rust and C# compile against the clients in this repo.
# Checks run with no network and a read-only repo; Go, Rust and C# first fetch
# their dependencies in a separate step that sees only its own deps-<language>
# work dir, never the generated code or another language's copy of it.
#
# USAGE: server-codegen-compile.sh [all | emit | check <language>]   (default: all)
# CODEGEN_COMPILE_USE_DOCKER=false runs the same commands on host toolchains.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
USE_DOCKER="${CODEGEN_COMPILE_USE_DOCKER:-true}"
LANGUAGES="java javascript python ruby php curl go rust csharp"
KNOWN_GAPS="$SCRIPT_DIR/server-codegen-compile.known-gaps"
# where an error names its file: javac, bash -n, go vet, rustc, dotnet, node, ruby, python, php
LOC_RE='[A-Za-z0-9_.-]+\.(java|sh|go|rs|cs|js|py|rb|php)(:|\(| line |", line | on line )[0-9]+'
# a failure that comes from a missing dependency or network, not from the generated code
NET_RE='dial tcp|no such host|GOPROXY=off|module lookup disabled|--offline|offline mode|failed to download|Unable to load the service index|NU1101|NU1102|NU1301|NETSDK1004|network is unreachable|Temporary failure in name resolution|Could not resolve host|proxyconnect'

if [ "$USE_DOCKER" = "true" ]; then BASE="/build"; else BASE="$REPO_ROOT"; fi
HOST_WORK="$REPO_ROOT/.tmp/server-codegen-gate"
WORK="$BASE/.tmp/server-codegen-gate"

# The golang and rust images keep their caches outside $HOME, where run-in-docker.sh
# mounts --cache go|cargo, so the fetch and check steps would not share them.
# shellcheck disable=SC2016 # expands in the container
GO_CACHE_ENV='GOMODCACHE="$HOME/go/pkg/mod"'

fatal() { echo "FATAL: $*" >&2; exit 1; }

# Each language must produce at least this many files: a shrunken corpus must
# not pass as a smaller green run. Raise a floor when the corpus grows.
floor_for() {
  case "$1" in
    java) echo 88 ;;
    curl) echo 83 ;;
    *) echo 90 ;;
  esac
}

# A syntax check can only find a syntax error; javac tells the two apart.
reasons_for() {
  case "$1" in
    java) echo "syntax error|does not compile" ;;
    go|rust|csharp) echo "does not compile" ;;
    *) echo "syntax error" ;;
  esac
}

# Every non-comment line must be "<language> <case> <reason>", once per case.
validate_gaps() {
  [ -f "$KNOWN_GAPS" ] || fatal "$KNOWN_GAPS is missing"
  local re='^([a-z]+) ([A-Za-z0-9_]+) (does not compile|syntax error)$'
  local n=0 line lang name reason seen=" " file
  file="$(basename "$KNOWN_GAPS")"
  while IFS= read -r line || [ -n "$line" ]; do
    n=$((n + 1))
    if [ -z "$line" ] || [ "${line:0:1}" = "#" ]; then continue; fi
    [[ "$line" =~ $re ]] || fatal "$file line $n is not '<language> <case> <does not compile|syntax error>'"
    lang="${BASH_REMATCH[1]}" name="${BASH_REMATCH[2]}" reason="${BASH_REMATCH[3]}"
    [[ " $LANGUAGES " == *" $lang "* ]] || fatal "$file line $n: '$lang' is not one of: $LANGUAGES"
    [[ "|$(reasons_for "$lang")|" == *"|$reason|"* ]] || fatal "$file line $n: a $lang gap is '$(reasons_for "$lang")'"
    [[ "$seen" != *" $lang:$name "* ]] || fatal "$file line $n: $lang $name is listed twice"
    seen="$seen$lang:$name "
  done <"$KNOWN_GAPS"
}

# Run first in every offline container, so a lost read-only mount or network
# isolation fails the gate. Tunnel devices exist in every netns but stay down.
# shellcheck disable=SC2016 # expands in the container
ISOLATION_CHECK='if ( : > /build/.codegen-isolation-probe ) 2>/dev/null; then
  rm -f /build/.codegen-isolation-probe; echo "FATAL: /build is writable; the check must mount the repo read-only" >&2; exit 1
fi
for i in /sys/class/net/*; do
  [ "${i##*/}" = lo ] || [ ! -d "$i" ] || [ "$(cat "$i/operstate")" = down ] || { echo "FATAL: network interface ${i##*/} is up; the check must run with --network none" >&2; exit 1; }
done'

# in_image image cache banner mode command [language]; mode is build (network,
# writable repo), fetch (network, read-only repo, only the language's
# deps-<language> work dir visible) or offline (no network, read-only repo).
in_image() {
  if [ "$USE_DOCKER" != "true" ]; then
    bash -c "$5"
    return
  fi
  local args=(-i "$1" -m 7g --banner-command "$3 (script: $(basename "$0"))") command="$5"
  if [ -n "$2" ]; then args+=(--cache "$2"); fi
  case "$4" in
    fetch) args+=(--read-only-repo -v "$WORK" -v "$HOST_WORK/deps-$6:$WORK/deps-$6") ;;
    offline)
      args+=(--read-only-repo -v "$HOST_WORK:$WORK" --network none)
      command="$ISOLATION_CHECK"$'\n'"$command"
      ;;
  esac
  "$SCRIPT_DIR/../run-in-docker.sh" "${args[@]}" -- bash -c "$command"
}

emit() {
  echo "--- :maven: compiling mockserver-core and mockserver-client-java, emitting generated code"
  in_image mockserver/mockserver:maven maven "emit" build "$(cat <<EOF
set -eu
rm -rf "$WORK"
mkdir -p "$WORK"
cd "$BASE/mockserver"
./mvnw -q -pl mockserver-client-java -am test-compile dependency:build-classpath \
  -Dmdep.outputFile=target/codegen-classpath.txt -Dmdep.includeScope=test -Djacoco.skip=true -T 1C
cp mockserver-client-java/target/codegen-classpath.txt "$WORK/java-classpath.txt"
java -cp "mockserver-core/target/test-classes:mockserver-core/target/classes:\$(cat mockserver-core/target/codegen-classpath.txt)" \
  org.mockserver.serialization.code.ServerCodegenSampleEmitter "$WORK/samples" "$BASE/test-fixtures/expectations"
EOF
)"
}

rust_manifest() {
  printf '[package]\nname = "codegen-samples"\nversion = "0.0.0"\nedition = "2021"\n\n[dependencies]\nmockserver-client = { path = "%s/mockserver-client-rust" }\nserde_json = "1"\n\n[workspace]\n' "$BASE"
}

# The command, run with the network, that fetches what the offline check needs.
fetch_command() {
  case "$1" in
    go) echo "export $GO_CACHE_ENV; cd \"$BASE/mockserver-client-go\" && GOTOOLCHAIN=local go mod download" ;;
    rust) cat <<EOF
set -eu
d="$WORK/deps-rust"
find "\$d" -mindepth 1 -delete
mkdir -p "\$d/src"
printf '%s' '$(rust_manifest)' > "\$d/Cargo.toml"
echo 'fn main() {}' > "\$d/src/main.rs"
cp "$BASE/mockserver-client-rust/Cargo.lock" "\$d/Cargo.lock"
cd "\$d"
CARGO_HOME="\$HOME/.cargo" cargo fetch --quiet
# the samples may add only themselves: every other pin is one the client is tested with
pins() { awk '/^name = /{n=\$3} /^version = /{print n, \$3}' "\$1" | grep -v '^"codegen-samples" ' | LC_ALL=C sort -u; }
pins "$BASE/mockserver-client-rust/Cargo.lock" > client.pins
pins Cargo.lock > samples.pins
extra=\$(LC_ALL=C comm -13 client.pins samples.pins)
[ -z "\$extra" ] || { echo "FATAL: the samples resolve crates the client's Cargo.lock does not pin: \$extra" >&2; exit 1; }
EOF
    ;;
    csharp) cat <<EOF
set -eu
c="$WORK/deps-csharp/csharp-client"
find "$WORK/deps-csharp" -mindepth 1 -delete
mkdir -p "\$c/src"
cp "$BASE/mockserver-client-dotnet/Directory.Build.props" "\$c/"
cp -R "$BASE/mockserver-client-dotnet/src/MockServer.Client" "\$c/src/"
rm -rf "\$c/src/MockServer.Client/bin" "\$c/src/MockServer.Client/obj"
printf '%s' '$(csharp_project)' > "$WORK/deps-csharp/deps.csproj"
dotnet restore "$WORK/deps-csharp/deps.csproj" -p:NuGetAudit=false -nologo -v quiet
EOF
    ;;
  esac
}

csharp_project() {
  printf '<Project Sdk="Microsoft.NET.Sdk"><PropertyGroup><OutputType>Exe</OutputType><TargetFramework>net10.0</TargetFramework><ImplicitUsings>enable</ImplicitUsings><Nullable>enable</Nullable></PropertyGroup><ItemGroup><ProjectReference Include="%s/deps-csharp/csharp-client/src/MockServer.Client/MockServer.Client.csproj" /></ItemGroup></Project>\n' "$WORK"
}

# The command, run inside the language's image, that checks the samples laid out
# under the directory in \$1; it exits non-zero when any of them fails. With
# PARSE_ONLY set, javac stops after parsing.
# shellcheck disable=SC2016 # the single-quoted commands expand in the container
check_command() {
  case "$1" in
    java) cat <<EOF
mkdir -p "\$1/../classes-\$\$"
javac --release 17 -encoding UTF-8 -proc:none -nowarn \${PARSE_ONLY:+-XDshould-stop.ifError=PARSE -XDshould-stop.ifNoError=PARSE} \
  -d "\$1/../classes-\$\$" -cp "$BASE/mockserver/mockserver-client-java/target/classes:\$(cat "$WORK/java-classpath.txt")" "\$1"/*.java
EOF
    ;;
    javascript) echo 'for f in "$1"/*.js; do node --check "$f" || exit 1; done' ;;
    python) echo 'python -m py_compile "$1"/*.py' ;;
    ruby) echo 'for f in "$1"/*.rb; do ruby -c "$f" >/dev/null || exit 1; done' ;;
    php) echo 'for f in "$1"/*.php; do out=$(php -l "$f" 2>&1) || { echo "$out" >&2; exit 1; }; done' ;;
    curl) echo 'for f in "$1"/*.sh; do bash -n "$f" || exit 1; done' ;;
    go)
      local module
      module="$(awk '/^module /{print $2; exit}' "$REPO_ROOT/mockserver-client-go/go.mod")"
      cat <<EOF
cd "\$1"
printf 'module codegensamples\n\ngo 1.21\n\nrequire $module v${module##*/v}.0.0\n\nreplace $module => $BASE/mockserver-client-go\n' > go.mod
cp "$BASE/mockserver-client-go/go.sum" go.sum
export GOPROXY=off GOFLAGS=-mod=mod GOTOOLCHAIN=local $GO_CACHE_ENV
go mod tidy && go vet ./...
EOF
    ;;
    rust) cat <<EOF
cd "\$1"
printf '%s' '$(rust_manifest)' > Cargo.toml
cp "$WORK/deps-rust/Cargo.lock" Cargo.lock
CARGO_HOME="\$HOME/.cargo" CARGO_TARGET_DIR="$WORK/rust-target" cargo check --quiet --bins --offline --locked
EOF
    ;;
    csharp) cat <<EOF
cd "\$1"
for d in */; do
  d="\${d%/}"
  printf '%s' '$(csharp_project)' > "\$d/\$d.csproj"
done
dotnet new sln -n samples --format sln >/dev/null
dotnet sln samples.sln add */*.csproj >/dev/null
dotnet restore samples.sln --source "\$HOME/.nuget/packages" -p:NuGetAudit=false -nologo -v quiet
dotnet build samples.sln --no-restore -nologo -v quiet -clp:ErrorsOnly
EOF
    ;;
  esac
}

image_for() {
  case "$1" in
    java) echo "mockserver/mockserver:maven maven" ;;
    javascript) echo "node:22 -" ;;
    python|curl) echo "python:3.12 -" ;;
    ruby) echo "ruby:3.3 -" ;;
    php) echo "composer:2@sha256:0c8e663f14c94d07b3c45b175c51f5a14718508f21fe4dd7e54f09488dd0ed71 -" ;;
    go) echo "golang:1.23 go" ;;
    rust) echo "rust:1 cargo" ;;
    csharp) echo "mcr.microsoft.com/dotnet/sdk:10.0 nuget" ;;
  esac
}

# A known gap is "<language> <case> <reason>": that case is checked on its own
# and must still FAIL for that reason, so a fixed gap fails the gate until its
# line is removed. For Java, "syntax error" means javac's parser rejects it, and
# "does not compile" means it parses but does not compile.
check() {
  local language="$1" image cache fetch
  read -r image cache <<<"$(image_for "$language")"
  [ -n "$image" ] || { echo "unknown language: $language" >&2; exit 2; }
  [ "$cache" = "-" ] && cache=""
  local gaps
  gaps="$(awk -v l="$language" '$1 == l && $3 == "syntax" {print $2 ":syntax"} $1 == l && $3 == "does" {print $2 ":compile"}' "$KNOWN_GAPS" | tr '\n' ' ')"
  fetch="$(fetch_command "$language")"
  if [ -n "$fetch" ]; then
    echo "--- :package: $language: fetching dependencies (only deps-$language of the work dir is mounted)"
    mkdir -p "$HOST_WORK/deps-$language"
    in_image "$image" "$cache" "fetch $language" fetch "$fetch" "$language"
  fi
  echo "--- :hammer_and_wrench: $language: checking the generated code (no network, read-only repo)"
  in_image "$image" "$cache" "check $language" offline "$(cat <<EOF
set -eu
lang=$language
src="$WORK/samples/\$lang"
expected=\$(awk -v l="\$lang" '\$1 == l {print \$2}' "$WORK/samples/manifest.txt")
[ -n "\$expected" ] || { echo "FATAL: the manifest has no \$lang entry" >&2; exit 1; }
work="$WORK/check-\$lang"
rm -rf "\$work"
mkdir -p "\$work/all"
cp -R "\$src/." "\$work/all/"
cases_dir="\$work/all"
if [ "\$lang" = rust ]; then cases_dir="\$work/all/src/bin"; fi
found=\$(ls "\$cases_dir" | wc -l | tr -d ' ')
if [ "\$found" != "\$expected" ] || [ "\$found" -lt "$(floor_for "$language")" ]; then
  echo "FATAL: \$lang: found \$found generated files, the manifest says \$expected, the floor is $(floor_for "$language")" >&2
  exit 1
fi
check_samples() {
$(check_command "$language")
}
for entry in $gaps; do
  gap=\${entry%%:*}
  match=\$(ls "\$cases_dir" | awk -v c="\$gap" '{n=\$0; sub(/\.[a-z]+\$/, "", n); sub(/^Sample_/, "", n); if (n == c) print \$0}')
  [ -n "\$match" ] || { echo "FATAL: known gap \$lang \$gap names no generated case; remove it" >&2; exit 1; }
  dest="\$work/gap-\$gap"
  if [ "\$lang" = rust ]; then dest="\$dest/src/bin"; fi
  mkdir -p "\$dest"
  mv "\$cases_dir/\$match" "\$dest/"
done
echo "    \$lang: \$(ls "\$cases_dir" | wc -l | tr -d ' ') generated file(s) must compile or parse"
check_samples "\$work/all"
for entry in $gaps; do
  gap=\${entry%%:*}
  kind=\${entry#*:}
  out="\$work/gap-\$gap.out"
  if [ "\$lang" = java ] && [ "\$kind" = compile ] && ! (PARSE_ONLY=1 check_samples "\$work/gap-\$gap") >"\$out" 2>&1; then
    echo "FATAL: known gap \$lang \$gap is listed as 'does not compile' but javac cannot parse it" >&2
    exit 1
  fi
  if [ "\$lang" = java ] && [ "\$kind" = syntax ]; then
    if (PARSE_ONLY=1 check_samples "\$work/gap-\$gap") >"\$out" 2>&1; then
      echo "FATAL: known gap \$lang \$gap now parses; remove its line from $(basename "$KNOWN_GAPS")" >&2
      exit 1
    fi
  elif (check_samples "\$work/gap-\$gap") >"\$out" 2>&1; then
    echo "FATAL: known gap \$lang \$gap now compiles; remove its line from $(basename "$KNOWN_GAPS")" >&2
    exit 1
  fi
  if [ "\$lang" = go ] || [ "\$lang" = rust ] || [ "\$lang" = csharp ]; then
    if grep -Eq '$NET_RE' "\$out"; then
      echo "FATAL: known gap \$lang \$gap fails for a dependency or network reason, not its listed one:" >&2
      grep -E '$NET_RE' "\$out" | head -n 3 >&2
      exit 1
    fi
  fi
  loc=\$(grep -oE '$LOC_RE' "\$out" | head -n 1 || true)
  echo "    \$lang: known gap \$gap still fails, as listed; first error at \${loc:-an unreported location}"
done
echo "--- :white_check_mark: \$lang: all \$found generated file(s) checked"
EOF
)"
}

PHASE="${1:-all}"
case "$PHASE" in
  emit) emit ;;
  check)
    case " $LANGUAGES " in *" ${2:-} "*) ;; *) echo "usage: $(basename "$0") check <$LANGUAGES>" >&2; exit 2 ;; esac
    validate_gaps
    check "$2"
    ;;
  all)
    validate_gaps
    emit
    emitted="$(awk '{print $1}' "$HOST_WORK/samples/manifest.txt" | sort | tr '\n' ' ')"
    expected="$(tr ' ' '\n' <<<"$LANGUAGES" | sort | tr '\n' ' ')"
    if [ "$emitted" != "$expected" ]; then
      echo "+++ :x: the emitter wrote [$emitted] but this gate checks [$expected]" >&2
      exit 1
    fi
    mkdir -p "$HOST_WORK/logs"
    pids=""
    for language in $LANGUAGES; do
      "$0" check "$language" >"$HOST_WORK/logs/$language.log" 2>&1 &
      pids="$pids $!:$language"
    done
    failed=""
    for entry in $pids; do
      if ! wait "${entry%%:*}"; then failed="$failed ${entry#*:}"; fi
    done
    for language in $LANGUAGES; do cat "$HOST_WORK/logs/$language.log"; done
    if [ -n "$failed" ]; then
      echo "+++ :x: generated code failed to compile or parse in:$failed" >&2
      exit 1
    fi
    echo "+++ :white_check_mark: the server's generated code compiles or parses in every language"
    ;;
  *) echo "usage: $(basename "$0") [all | emit | check <language>]" >&2; exit 2 ;;
esac
