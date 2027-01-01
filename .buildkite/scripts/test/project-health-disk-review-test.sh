#!/usr/bin/env bash
# Network-free checks for the project-health skill's disk_review.sh, against throwaway git
# repos and worktrees and stub lsof, ps, sysctl, find and docker. The review only reports:
# each rule that keeps an item off the owner list, or that says what removing it would lose,
# has a case here that fails when the rule alone is removed.
# Run: .buildkite/scripts/test/project-health-disk-review-test.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
SCRIPT="$REPO_ROOT/.opencode/skills/project-health/disk_review.sh"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/disk-review-test.XXXXXX")"; WORK="$(cd "$WORK" && pwd -P)"
trap 'rm -rf "$WORK"' EXIT
FAILS=0
ok()  { echo "  ok   $1"; }
bad() { echo "  FAIL $1" >&2; FAILS=$((FAILS + 1)); }
g()   { git -c user.email=t@example.invalid -c user.name=t -c init.defaultBranch=master -c commit.gpgsign=false "$@"; }
old() { find "$@" -exec touch -h -t 202601010000 {} + 2>/dev/null || true; }
U=$(id -u)
c() { printf '%02d%062d' "$1" 0; }
row() { local IFS=$'\037'; printf '%s\n' "$*"; }
EMPTY=4b825dc642cb6eb9a060e54bf8d69288fbee4904

stubs() {
  local b="$1/bin"; mkdir -p "$b"
  cat > "$b/lsof" <<'EOF'
#!/usr/bin/env bash
[ -f "$STUB/lsof-empty" ] && exit 0
echo p1; echo "n/"
[ -f "$STUB/inuse" ] && sed 's/^/n/' "$STUB/inuse"
[ -f "$STUB/lsof-partial" ] && exit 1
exit 0
EOF
  cat > "$b/ps" <<'EOF'
#!/usr/bin/env bash
cat "$STUB/ps" 2>/dev/null; echo "/bin/zsh"
[ -f "$STUB/ps-broken" ] && exit 1
exit 0
EOF
  cat > "$b/find" <<'EOF'
#!/usr/bin/env bash
case " $* " in *"${STUB_FIND_FAIL:-//none//}"*" HEAD "*) exit 1;; esac
case " $* " in *" HEAD "*) [ -n "${STUB_FIND_SLOW:-}" ] && exec sleep 30;; esac
exec /usr/bin/find "$@"
EOF
  cat > "$b/sysctl" <<'EOF'
#!/usr/bin/env bash
echo "{ ${STUB_LOAD:-1.00} 1.00 1.00 }"
EOF
  cat > "$b/docker" <<'EOF'
#!/usr/bin/env bash
echo "$*" >> "$STUB/docker.log"
last=""; for a in "$@"; do last=$a; done
US=$(printf '\037')
case "$1" in
  context) [ -f "$STUB/ctx-broken" ] && exit 1
    case $2 in show) echo test;; *) if [ -f "$STUB/ctx-remote" ]; then echo tcp://198.51.100.7:2376; else echo "unix://$STUB/docker.sock"; fi;; esac
    exit 0;;
esac
{ [ -f "$STUB/docker-down" ] || [ ! -S "$STUB/docker.sock" ]; } && exit 1
case "$1 $2" in
  "info --format") echo id;;
  "ps -q") [ -f "$STUB/psq-broken" ] && exit 1; awk -F "$US" '$3 == "running" { print $1 }' "$STUB/docker-ps";;
  "ps -a") awk -F "$US" -v OFS="$US" '{ print $1, $2, $3, $4, "Exited (0) 2 weeks ago", $5, $6, $7 }' "$STUB/docker-ps";;
  "inspect -f") case "$3" in
      *Mounts*) cat "$STUB/docker-mounts" 2>/dev/null; true;;
    esac;;
  "images --no-trunc") cat "$STUB/docker-images";;
  "volume ls") cat "$STUB/docker-volumes" 2>/dev/null; true;;
  "buildx inspect") if [ -f "$STUB/builder-remote" ]; then echo "Driver:        remote"; else echo "Driver:        docker"; fi;;
  "buildx du") cat "$STUB/docker-cache";;
  *) exit 3;;
esac
EOF
  chmod +x "$b"/*
}

# fixture <name>: a main checkout (mod/pom.xml, ui/package.json) with an origin, a scratch root
# and stubs. Sets F, M (main), W (worktree folder), SR, SP (a scratchpad), STUB.
fixture() {
  F="$WORK/$1"; M="$F/main"; W="$M/.claude/worktrees"; SR="$F/claude-$U"; SP="$SR/s/111/scratchpad"; STUB="$F/stub"
  mkdir -p "$F" "$SP" "$STUB" "$F/home/.m2/repository/org/x"
  echo jar > "$F/home/.m2/repository/org/x/a.jar"
  stubs "$F"; sock "$STUB/docker.sock"; : > "$STUB/ps"; : > "$STUB/docker-ps"; : > "$STUB/docker-images"; : > "$STUB/docker-cache"
  g init -q --bare "$F/remote.git"; g init -q "$M"
  mkdir -p "$M/.opencode/skills/project-health" "$M/scripts" "$M/.tmp" "$M/mod" "$M/ui"
  echo skill > "$M/.opencode/skills/project-health/SKILL.md"
  echo 'image: mockserver/mockserver:7.3.0' > "$M/scripts/run.sh"
  echo '<project/>' > "$M/mod/pom.xml"; echo '{}' > "$M/ui/package.json"
  printf '.tmp/*\n!.tmp/.gitkeep\ntarget\nnode_modules\n.claude/worktrees/\n' > "$M/.gitignore"
  : > "$M/.tmp/.gitkeep"; echo base > "$M/a.txt"
  (cd "$M" && git add -A && g commit -q -m base && git remote add origin "$F/remote.git" \
     && git push -q origin HEAD:refs/heads/master && git fetch -q origin)
  mkdir -p "$W"
}
sock() { (cd "$(dirname "$1")" && python3 -c 'import socket, sys; socket.socket(socket.AF_UNIX).bind(sys.argv[1])' "$(basename "$1")"); }
wt() { g -C "$M" worktree add -q -b "$1" "${2:-$W/$1}" origin/master >/dev/null 2>&1; }
builds() { mkdir -p "$1/mod/target" "$1/ui/node_modules/x"; echo c > "$1/mod/target/a.class"; echo j > "$1/ui/node_modules/x/i.js"; }
commit_in() { (cd "$1" && shift && "$@" && g commit -q -m change); }
clone() { g clone -q "$M" "$1"; }
bare_with_commit() { g init -q --bare "$1"; g --git-dir "$1" update-ref refs/heads/only "$(g --git-dir "$1" commit-tree -m only "$EMPTY")"; }
pwn() { printf '#!/bin/sh\ntouch "%s/PWNED-%s"\n' "$F" "$1" > "$F/pwn-$1.sh"; chmod +x "$F/pwn-$1.sh"; echo "$F/pwn-$1.sh"; }
age_all() { old "$SR" "$M/.tmp" "$M/.git/worktrees" "$W" "$M/mod" "$F/outside"* ; }
run() {
  local from="$M"; [ "${1:-}" = --from ] && { from=$2; shift 2; }
  (cd "$from" && PATH="$F/bin:$PATH" STUB="$STUB" DISK_SCRATCH_ROOT="${DSR:-$SR}" DISK_CACHE_HOME="$F/home" \
     bash "$SCRIPT" "$@" 2>&1) || true
}
rows() { printf '%s\n' "$OUT" | grep -E "^\| $1 \|" || true; }
rowof() { rows "$1" | grep -F -e "$2" || true; }
listed()     { if [ -n "$(rowof "$1" "$2")" ]; then ok "$3"; else bad "$3: no $1 row with '$2'"; fi; }
not_listed() { if [ -n "$(rowof "$1" "$2")" ]; then bad "$3: $(rowof "$1" "$2" | head -1)"; else ok "$3"; fi; }
says() { if grep -qE -e "$3" <<<"$(rowof "$1" "$2")"; then ok "$2: $3"; else bad "$2 wanted /$3/: $(rowof "$1" "$2")"; fi; }
has()    { if [[ $OUT == *"$2"* ]]; then ok "$1"; else bad "$1: wanted '$2' in: $(printf %s "$OUT" | head -5)"; fi; }
hasnt()  { if [[ $OUT == *"$2"* ]]; then bad "$1: found '$2'"; else ok "$1"; fi; }

echo "--- one fixture with a case for every rule"
fixture main
for w in unit-build unit-self unit-busy unit-recent unit-locked unit-claimed unit-tmppom unit-linkdir unit-linkparent \
         unit-notignored unit-tracked unit-deep unit-mount unit-mid unit-ptr unit-lk unit-gone unit-nest unit-bare \
         unit-e1 unit-e2 unit-e7 periodic-e10 Embargo-Case; do wt "$w"; done
for w in unit-build unit-self unit-busy unit-recent unit-locked unit-claimed unit-mount unit-mid unit-ptr unit-lk unit-gone periodic-e10 Embargo-Case; do builds "$W/$w"; done
echo "$W/unit-ptr" > "$M/.tmp/active-worktree"
wt unit-out "$F/outside9"
mv "$W/unit-lk" "$F/outside7"; ln -s "$F/outside7" "$W/unit-lk"; rm -rf "$W/unit-gone"
mkdir -p "$W/unit-build/target" "$W/unit-build/.tmp/out"; echo x > "$W/unit-build/target/root.bin"; echo n > "$W/unit-build/.tmp/out/notes.md"
echo "$W/unit-busy" > "$STUB/inuse"
g -C "$M" worktree lock --reason held "$W/unit-locked"
mkdir -p "$M/.tmp/project-health/claims/k1"; echo "key: x, worktree unit-claimed" > "$M/.tmp/project-health/claims/k1/claim"
commit_in "$W/unit-tmppom" sh -c 'mkdir -p .tmp/mod && echo p > .tmp/mod/pom.xml && git add -f .tmp/mod/pom.xml'
mkdir -p "$W/unit-tmppom/.tmp/mod/target"
mkdir -p "$F/outside2"; ln -s "$F/outside2" "$W/unit-linkdir/mod/target"
commit_in "$W/unit-linkparent" sh -c 'mkdir lnk && echo p > lnk/pom.xml && git add lnk/pom.xml'
mkdir -p "$F/outside3/target"; rm -rf "$W/unit-linkparent/lnk"; ln -s "$F/outside3" "$W/unit-linkparent/lnk"
commit_in "$W/unit-notignored" sh -c 'echo "!target" > mod/.gitignore && git add mod/.gitignore'; mkdir -p "$W/unit-notignored/mod/target"
mkdir -p "$W/unit-tracked/mod/target"; echo k > "$W/unit-tracked/mod/target/keep.txt"; commit_in "$W/unit-tracked" git add -f mod/target/keep.txt
mkdir -p "$W/unit-deep/ui/node_modules/a/b"; echo t > "$W/unit-deep/ui/node_modules/a/b/t.js"; commit_in "$W/unit-deep" git add -f ui/node_modules/a/b/t.js
mkdir -p "$W/unit-nest/mod/target" "$W/unit-nest/ui/node_modules"
clone "$W/unit-nest/mod/target/clone"; commit_in "$W/unit-nest/mod/target/clone" sh -c 'echo x > n.txt && git add n.txt'
g -C "$M" worktree add -q --detach "$W/unit-nest/ui/node_modules/wt" origin/master >/dev/null 2>&1
mkdir -p "$W/unit-bare/mod"; bare_with_commit "$W/unit-bare/mod/target/mirror"
g -C "$M" worktree add -q --detach "$W/unit-tab	x" origin/master >/dev/null 2>&1; builds "$W/unit-tab	x"
wt unit-esc; E="$W/unit-esc/a"$'\n'"b"; mkdir -p "$E/target"; echo c > "$E/target/x.class"
commit_in "$W/unit-esc" sh -c 'echo "<project/>" > "$1/pom.xml" && git add -- "$1/pom.xml"' _ "$E"
mkdir -p "$W/unit-e1/.tmp/out"; echo findings > "$W/unit-e1/.tmp/out/notes.md"; builds "$W/unit-e1"
commit_in "$W/unit-e2" sh -c 'echo u > u.txt && git add u.txt'; (cd "$W/unit-e2" && echo s > s.txt && git add s.txt)
(cd "$W/unit-e7" && echo r > r.txt && git add r.txt && g commit -q -m r \
   && GIT_SEQUENCE_EDITOR="sed -i.bak '1i\\
break
'" g rebase -q -i origin/master >/dev/null 2>&1) || true
# scratch: 111 idle, 222 changed recently, 333 and 334 used by a process, 444 a link, 6xx/7xx/9xx repositories
clone "$SP/e3/repo"; mkdir -p "$SP/e3/repo/.tmp/project-health/reports"; echo r > "$SP/e3/repo/.tmp/project-health/reports/review.md"
mkdir -p "$SP/e4/a/b" "$SP/e5" "$SP/e6" "$SP/e9/sub/deeper"; clone "$SP/e4/a/b/repo"; commit_in "$SP/e4/a/b/repo" sh -c 'echo x > n.txt && git add n.txt'
echo pushed > "$SP/e5/git-push.log"; echo advisory > "$SP/e6/ghsa-notes.json"; echo e > "$SP/e9/sub/deeper/embargo-note.txt"
g -C "$M" worktree add -q --detach "$SP/e8/a/b/c/wt" origin/master >/dev/null 2>&1
mkdir -p "$F/outside6/x"; ln -s "$F/outside6" "$SR/s/444"
mkdir -p "$SR/s/222/x" "$SR/s/333/y" "$SR/s/334/scratchpad"; echo "$SR/s/333" >> "$STUB/inuse"; echo "${SR#/private}/s/334/scratchpad" >> "$STUB/inuse"
clone "$SR/s/666/c"; (cd "$SR/s/666/c" && git checkout -q --detach && echo d > d.txt && git add d.txt && g commit -q -m detached)
clone "$SR/s/667/c"; (cd "$SR/s/667/c" && echo s >> a.txt && g stash -q)
clone "$SR/s/668/c"; echo u > "$SR/s/668/c/untracked.txt"
clone "$SR/s/669/c"; g -C "$SR/s/669/c" config filter.evil.clean "$(pwn filter)"; echo '* filter=evil' > "$SR/s/669/c/.gitattributes"; echo m >> "$SR/s/669/c/a.txt"
clone "$SR/s/670/c"; g -C "$SR/s/670/c" config core.fsmonitor "$(pwn fsm)"; echo m >> "$SR/s/670/c/a.txt"
clone "$SR/s/701/c"; commit_in "$SR/s/701/c" sh -c 'echo r > r.txt && git add r.txt'; g -C "$SR/s/701/c" reset -q --hard HEAD~1
mkdir -p "$SR/s/714/pkg"; echo x > "$SR/s/714/pkg/HEAD"
clone "$SR/s/715/c"; g -C "$SR/s/715/c" tag only-tag "$(g -C "$SR/s/715/c" commit-tree -p HEAD -m tagged "$EMPTY")"
clone "$SR/s/704/c"; (cd "$SR/s/704/c" && echo m >> a.txt && git add a.txt)
clone "$SR/s/705/c"; (cd "$SR/s/705/c" && echo n > new.txt && git add new.txt)
mkdir -p "$SR/s/706"; bare_with_commit "$SR/s/706/mirror"
clone "$SR/s/707/c"; g -C "$SR/s/707/c" config extensions.worktreeConfig true
g -C "$SR/s/707/c" config --worktree filter.evil.clean "$(pwn wtcfg)"; echo '* filter=evil' > "$SR/s/707/c/.gitattributes"; echo m >> "$SR/s/707/c/a.txt"
for i in $(seq 21); do bare_with_commit "$SR/s/708/r$i"; done
mkdir -p "$SR/s/709/x"
clone "$SR/s/712/c"; mkdir -p "$SR/s/712/c/.tmp"; echo p > "$SR/s/712/c/.tmp/wip.patch"
mkdir -p "$SR/s/713/fake/objects" "$SR/s/713/fake/refs"; echo junk > "$SR/s/713/fake/HEAD"
clone "$SR/s/901/c"; printf '[filter "evil"]\n\tclean = %s\n' "$(pwn include)" > "$SR/s/901/inc"
g -C "$SR/s/901/c" config include.path "$SR/s/901/inc"; echo '* filter=evil' > "$SR/s/901/c/.gitattributes"; echo m >> "$SR/s/901/c/a.txt"
clone "$SR/s/902/c"; printf '[filter "evil"]\n\tclean = %s\n' "$(pwn includeif)" > "$SR/s/902/inc"
g -C "$SR/s/902/c" config "includeIf.gitdir:$SR/.path" "$SR/s/902/inc"; echo '* filter=evil' > "$SR/s/902/c/.gitattributes"; echo m >> "$SR/s/902/c/a.txt"
mkdir -p "$M/.tmp/old-scratch" "$M/.tmp/decisions" "$M/.tmp/noted-x" "$M/.tmp/it's-old" "$M/.tmp/odd
name"; echo a > "$M/.tmp/old-scratch/a.bin"; echo d > "$M/.tmp/decisions/d.md"
echo "noted-x" >> "$M/.tmp/project-health/claims/k1/claim"; ln -s "$F/outside6" "$M/.tmp/linked"
# docker: id, name, state, image, then the labels org.testcontainers, .hash and com.docker.compose.project
{ row "$(c 1)" tc-running running testcontainers/ryuk true "" ""
  row "$(c 2)" tc-old exited redis:7 true "" ""
  row "$(c 5)" mockserver-dev exited mockserver/mockserver:x "" "" ""
  row "$(c 6)" tc-compose exited redis:7 true "" p
  row "$(c 7)" spoofed exited postgres:16 "x,org.testcontainers=true," "" ""
  row "$(c 10)" tc-reuse exited redis:7 true abc ""; } > "$STUB/docker-ps"
echo "$W/unit-mount" > "$STUB/docker-mounts"
{ row "sha256:$(c 11)" '<none>' '<none>' "14 months ago" 1.5GB
  row "sha256:$(c 12)" mockserver/mockserver old "3 months ago" 500MB
  row "sha256:$(c 13)" mockserver/mockserver snapshot "2 days ago" 500MB
  row "sha256:$(c 14)" mockserver/mockserver 7.3.0 "6 months ago" 500MB
  row "sha256:$(c 15)" node 22 "1 month ago" 1GB; } > "$STUB/docker-images"
{ echo mockserver-m2-cache; echo other-db; row "$(c 20)" true; echo "$(c 21)"; } > "$STUB/docker-volumes"
printf '1GB\t10 days ago\ttrue\n2GB\t3 hours ago\ttrue\n4GB\t20 days ago\tfalse\n' > "$STUB/docker-cache"
age_all; find "$W/unit-mid" "$M/.git/worktrees/unit-mid" -exec perl -e '$t = time - 48 * 3600; utime $t, $t, @ARGV' {} +
touch "$SR/s/222/x" "$W/unit-recent/a.txt"
touch "$WORK/marker"

OUT=$(STUB_FIND_FAIL="$SR/s/709 " run --from "$W/unit-self")
echo "--- report mode changes nothing"
changed=$(find "$F" -newer "$WORK/marker" -not -path "$STUB/*" -not -path "$STUB" -not -path "$M/.tmp/project-health*" -print)
[ -z "$changed" ] && ok "nothing but its state file changed" || bad "changed: $changed"
[ -z "$(find "$F" -name 'PWNED-*' -print)" ] && ok "no repository config ran a command" || bad "ran: $(find "$F" -name 'PWNED-*')"
has "the header gives the thresholds" "low below 25 GB, critical below 12 GB"
has "the report line says nothing was removed" "nothing removed"
hasnt "no warning when the process list was read" "Not checked for running processes"

echo "--- worktrees"
listed build "/unit-build " "an idle worktree's build output is listed"
has "its command names the declared build folders" "rm -rf -- '$W/unit-build/mod/target' '$W/unit-build/ui/node_modules'"
hasnt "never an undeclared folder" "'$W/unit-build/target'"
for w in unit-self unit-busy unit-recent unit-locked unit-claimed unit-tmppom unit-linkdir unit-linkparent unit-notignored \
         unit-tracked unit-deep unit-mount unit-ptr unit-lk unit-gone periodic-e10 Embargo-Case; do
  not_listed build "/$w" "no build row for $w"
done
listed build "/unit-mid " "a worktree unused for a day gets a build row"
listed build "/unit-tab?x " "a name with a tab is shown with the tab replaced"
hasnt "and gets no command to paste" "unit-tab	x"
not_listed worktree "/unit-mid " "but no worktree row before 72 h"
says build "/unit-nest " "1 registered worktree\(s\); 2 repo\(s\) with [1-9][0-9]* commit\(s\)"
says build "/unit-bare " "1 repo\(s\) with 1 commit\(s\)"
for w in unit-nest unit-bare; do says build "/$w " "not counted as rebuildable"; done
if grep -q "not counted" <<<"$(rowof build "/unit-build ")"; then bad "a build folder with no repository is rebuildable"; else ok "a build folder with no repository is rebuildable"; fi
listed build "/unit-esc " "a build folder with a newline in its path is listed"
if grep -q "unit-esc/a$" <<<"$OUT"; then bad "the newline path was printed raw"; else ok "the newline path gets no command"; fi
listed worktree "/unit-e1" "a landed, idle worktree goes to the owner"
says worktree "/unit-e1" "1 ignored item\(s\)"
says worktree "/unit-e2" "1 commit\(s\) not on origin/master, 1 staged"
says worktree "/unit-e7" "rebase-merge in progress"
not_listed worktree "outside9" "a worktree outside the worktree folders is not listed"
for w in unit-self unit-busy unit-recent unit-locked unit-claimed unit-ptr unit-lk unit-gone periodic-e10 Embargo-Case; do
  not_listed worktree "/$w " "no worktree row for $w"
done
has "the worktree command is git worktree remove" "worktree remove '$W/unit-e1'"
hasnt "never --force" "--force"

echo "--- scratch"
listed scratch "<scratch>/s/111 " "an idle session scratchpad is listed"
says scratch "<scratch>/s/111 " "1 registered worktree\(s\); 3 repo\(s\) with [1-9][0-9]* commit\(s\)"
nn=$(rowof scratch '<scratch>/s/111 ' | sed -n 's/.* \([0-9][0-9]*\) file(s).*/\1/p')
[ "${nn:-0}" -ge 5 ] && ok "it counts files at any depth ($nn)" || bad "it counted ${nn:-no} files"
for s in 222 333 334 444; do not_listed scratch "<scratch>/s/$s" "s/$s is in use or a link"; done
says scratch "/s/666 " "with [1-9][0-9]* commit\(s\)"
says scratch "/s/701 " "with 1 commit\(s\)"
says scratch "/s/715 " "with 1 commit\(s\)"
says scratch "/s/714 " "^\| scratch \|[^|]*\|[^|]*\|[^|]*\|[^|]*\| 0 registered worktree\(s\); 0 repo\(s\)"
says scratch "/s/667 " "1 stash entr\(ies\)"
says scratch "/s/668 " " 1 changed or untracked"
says scratch "/s/670 " " 1 changed or untracked"
says scratch "/s/704 " " 1 staged"
says scratch "/s/705 " " 1 staged"
says scratch "/s/706 " "1 repo\(s\) with 1 commit\(s\)"
says scratch "/s/712 " " 1 ignored item"
for s in 669 707 708 709 713 901 902; do says scratch "/s/$s " "^.*unknown, look before deleting"; done
listed scratch "<main>/.tmp/old-scratch" "an idle .tmp folder is listed"
for x in decisions project-health noted-x linked; do not_listed scratch "<main>/.tmp/$x" ".tmp/$x is not listed"; done
has "a name with a quote is quoted in the command" "rm -rf -- '$M/.tmp/it'\\''s-old'"
hasnt "a name with a control character gets no command" "rm -rf -- '$M/.tmp/odd"

echo "--- docker"
listed docker-container "$(c 2 | cut -c1-12) (tc-old)" "a stopped Testcontainers container is listed"
has "with its command" "docker container rm -- $(c 2 | cut -c1-12)"
says docker-container "(tc-reuse)" "reusable Testcontainers"
says docker-container "(tc-compose)" "compose container"
listed docker-container "(mockserver-dev)" "a container named like this project's is listed"
not_listed docker-container "(tc-running)" "a running container is not listed"
not_listed docker-container "(spoofed)" "a label value that only contains the Testcontainers label does not count"
listed docker-image "sha256:$(c 11)" "an unused untagged image is listed"
listed docker-image "mockserver/mockserver:old" "an unused project image is listed"
not_listed docker-image "7.3.0" "an image the repository names is not listed"
not_listed docker-image "node" "another project's image is not listed"
listed docker-volume "mockserver-m2-cache" "a project volume is listed"
listed docker-volume "$(c 20)" "a Testcontainers volume is listed"
not_listed docker-volume "other-db" "another project's volume is not listed"
not_listed docker-volume "$(c 21)" "an unlabelled anonymous volume is not listed"
has "the others are counted, with no command" "Not listed: 2 unused Docker volume(s)"
hasnt "and get no command" "other-db"
listed docker-cache "| 1.0 GB |" "only reclaimable build cache unused for 7 days is counted"
has "the cache command is age-filtered on the context's builder" "docker buildx prune --builder 'test' --filter until=168h"
w=$(awk '!/^(context|info|ps|inspect|images|volume ls|buildx (inspect|du)) / { print; exit }' "$STUB/docker.log")
[ -z "$w" ] && ok "only read-only docker commands ran" || bad "a docker command that changes things ran: $w"
has "package caches are sized" "Package caches (size only): ~/.m2"

echo "--- the real reason, and the rest still shown"
fixture why; wt unit-a; builds "$W/unit-a"; age_all
touch "$STUB/lsof-partial"; OUT=$(run); has "lsof failing is named" "Not checked for running processes: lsof failed"
listed build "/unit-a " "and the rows are still listed"; says build "/unit-a " "not checked for running processes"
rm "$STUB/lsof-partial"; touch "$STUB/lsof-empty"; OUT=$(run); has "lsof printing nothing is named" "lsof printed nothing"
rm "$STUB/lsof-empty"; touch "$STUB/ps-broken"; OUT=$(run); has "ps failing is named" "Not checked for running processes: ps failed"
rm "$STUB/ps-broken"; touch "$STUB/psq-broken"; OUT=$(run); has "docker ps failing is named" "container mounts are unknown: docker could not list"
rm "$STUB/psq-broken"; OUT=$(DOCKER_HOST=tcp://198.51.100.7:2376 run)
has "a remote DOCKER_HOST is named" "Docker not checked: the endpoint tcp://198.51.100.7:2376 (DOCKER_HOST) is not a local socket"
listed build "/unit-a " "and the rest is still listed"
touch "$STUB/ctx-remote"; OUT=$(run); has "a remote context is named" "(context test) is not a local socket"
rm "$STUB/ctx-remote"; touch "$STUB/ctx-broken"; OUT=$(run); has "an unreadable context is named" "could not read the Docker endpoint"
rm "$STUB/ctx-broken"; touch "$STUB/docker-down"; OUT=$(run); has "a daemon that does not answer is named" "Docker did not answer"
rm "$STUB/docker-down"; mv "$STUB/docker.sock" "$STUB/sock.off"; OUT=$(run)
has "no socket is named" "no socket at"; hasnt "and no Docker is not a process warning" "Not checked for running processes"
mv "$STUB/sock.off" "$STUB/docker.sock"; touch "$STUB/builder-remote"; : > "$STUB/docker.log"; printf '1GB\t10 days ago\ttrue\n' > "$STUB/docker-cache"; OUT=$(run)
not_listed docker-cache "GB" "a builder that is not local gets no cache row"
grep -q 'buildx du' "$STUB/docker.log" && bad "a builder that is not local was measured" || ok "and is not measured"
OUT=$(STUB_LOAD=99 run); has "a busy load gate stops the review" "could not check: load gate busy"

echo "--- time limit"
fixture slow; wt unit-s; builds "$W/unit-s"; age_all
s0=$SECONDS; OUT=$(STUB_FIND_SLOW=1 DISK_BUDGET_S=4 run); took=$((SECONDS - s0))
[ $took -lt 20 ] && ok "a slow search is stopped at the budget (${took}s)" || bad "the run took ${took}s"
says build "/unit-s " "unknown, look before deleting"
has "the stop is named" "Stopped at the 4 s time limit"; has "and the report still ends" "disk: free"

echo "--- refusals"
fixture refuse
OUT=$(DSR="$F/notclaude" run); mkdir -p "$F/notclaude"; OUT=$(DSR="$F/notclaude" run)
has "a scratch root not named claude-<uid> is refused" "refused: scratch root"
OUT=$( (cd "$WORK" && PATH="$F/bin:$PATH" bash "$SCRIPT" 2>&1) || true); has "outside a checkout it refuses" "refused: not in a git checkout"
g init -q "$F/stranger"; OUT=$( (cd "$F/stranger" && PATH="$F/bin:$PATH" bash "$SCRIPT" 2>&1) || true)
has "another repository is refused" "refused: not this project's checkout"
g -C "$M" worktree add -q --detach "$F/elsewhere" origin/master >/dev/null 2>&1
OUT=$(run --from "$F/elsewhere"); has "a worktree outside the worktree folders is refused" "refused: run it from"
OUT=$(run --clean); has "there is no --clean" "refused: usage"

echo "--- --check: one df, and when the full review is due"
fixture check
LF="$M/.tmp/project-health/disk-review/last-full"; mkdir -p "${LF%/*}"
echo $(( $(date +%s) - 7 * 3600 )) > "$LF"; OUT=$(DISK_LOW_GB=999999 run --check); has "a low disk is due after 6 h" "level low; full review due (free space is low)"
echo $(( $(date +%s) - 5 * 3600 )) > "$LF"; OUT=$(DISK_LOW_GB=999999 run --check); has "but not before" "not due (last 5 h ago)"
OUT=$(DISK_LOW_GB=999999 DISK_CRITICAL_GB=999999 run --check); has "critical is named" "level critical"
echo $(( $(date +%s) - 25 * 3600 )) > "$LF"; OUT=$(DISK_LOW_GB=0 DISK_CRITICAL_GB=0 run --check); has "a day later it is due" "level ok; full review due (daily)"
[ -s "$STUB/docker.log" ] && bad "--check ran docker" || ok "--check runs no docker"
OUT=$(run); [ "$(cat "$LF")" -ge $(( $(date +%s) - 60 )) ] && ok "the full review records when it ran" || bad "last-full was not written"
rm "$LF"; echo 5 > "$F/victim"; ln -s "$F/victim" "$LF"; OUT=$(run)
[ "$(cat "$F/victim")" = 5 ] && ok "it does not write through a link at last-full" || bad "it wrote through the last-full link"
has "and says so" "Not recorded: "

if [ "$FAILS" -gt 0 ]; then echo "--- $FAILS check(s) FAILED"; exit 1; fi
echo "--- all disk_review.sh checks passed"
