#!/usr/bin/env bash
# project-health disk review: it measures and reports, and deletes and changes nothing. Its only
# write is $MAIN/.tmp/project-health/disk-review/last-full. Exit 0 done, 1 refused, 2 could not check.
#   disk_review.sh --check   free space, and whether the full review is due (one df)
#   disk_review.sh           each item that looks unused, what removing it would lose, the command
# Tested by .buildkite/scripts/test/project-health-disk-review-test.sh.
set -uo pipefail
shopt -s nullglob
refuse() { echo "refused: $1"; exit 1; }
cnc() { echo "disk: could not check: $1"; exit 2; }
isnum() { case $1 in ''|*[!0-9]*) return 1;; esac; }
setting() { local v; eval "v=\${$1:-$2}"; isnum "$v" || refuse "$1 must be a whole number"; printf %s "$v"; }
LOW_GB=$(setting DISK_LOW_GB 25) CRIT_GB=$(setting DISK_CRITICAL_GB 12)
EVERY_H=$(setting DISK_REVIEW_EVERY_H 24) LOW_EVERY_H=$(setting DISK_LOW_EVERY_H 6)
IDLE_H=$(setting DISK_IDLE_H 72) BUILD_H=$(setting DISK_BUILD_IDLE_H 24) DOCKER_D=$(setting DISK_DOCKER_AGE_D 7)
BUDGET=$(setting DISK_BUDGET_S 600) ITEM_S=$(setting DISK_ITEM_TIMEOUT_S 60) MAX_LOAD=$(setting DISK_MAX_LOAD 24) MAX_MVN=$(setting DISK_MAX_MVN 3)
case "$*" in --check|'') ;; *) refuse usage;; esac

# ---- roots: this project's main checkout, its worktree folders, the scratch root
unset GIT_DIR GIT_COMMON_DIR GIT_WORK_TREE GIT_INDEX_FILE
common=$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null) || refuse "not in a git checkout"
MAIN=$(cd "$common/.." 2>/dev/null && pwd -P) || refuse "no main checkout"
[ "$(cd "$common" 2>/dev/null && pwd -P)" = "$MAIN/.git" ] || refuse "the git folder is not the main checkout's .git"
[ -f "$MAIN/.opencode/skills/project-health/SKILL.md" ] || refuse "not this project's checkout"
TOP=$(cd "$(git rev-parse --show-toplevel 2>/dev/null)" 2>/dev/null && pwd -P) || refuse "no work tree"
WT_ROOTS=("$MAIN/.claude/worktrees" "$MAIN/.worktrees" "$MAIN/.tmp/worktrees")
in_wt_root() { local r; for r in "${WT_ROOTS[@]}"; do case $1 in "$r"/*) return 0;; esac; done; return 1; }
[ "$TOP" = "$MAIN" ] || in_wt_root "$TOP" || refuse "run it from the main checkout or one of its worktrees"
UIDN=$(id -u) SR=""
if [ -n "${DISK_SCRATCH_ROOT:-}" ]; then SR=$(cd "$DISK_SCRATCH_ROOT" 2>/dev/null && pwd -P) || refuse "scratch root missing"
else for c in "/private/tmp/claude-$UIDN" "/tmp/claude-$UIDN"; do [ -d "$c" ] && { SR=$(cd "$c" && pwd -P); break; }; done; fi
[ -z "$SR" ] || [[ ${SR##*/} =~ ^claude-[0-9]+$ ]] || refuse "scratch root is not a claude-<uid> folder"
CACHE_HOME=${DISK_CACHE_HOME:-$HOME} DR="$MAIN/.tmp/project-health/disk-review" NOW=$(date +%s)
gb() { awk -v k="${1:-0}" 'BEGIN { printf "%.1f", k / 1048576 }'; }
ago() { local h=$(( (NOW - $1) / 3600 )); if [ $h -ge 48 ]; then echo "$((h / 24)) d"; else echo "$h h"; fi; }
FREE=$(df -Pk "$MAIN" 2>/dev/null | awk 'NR == 2 { print $4 }'); isnum "$FREE" || cnc "df"
level=ok; [ "$FREE" -lt $((LOW_GB * 1048576)) ] && level=low; [ "$FREE" -lt $((CRIT_GB * 1048576)) ] && level=critical
if [ "${1:-}" = --check ]; then
  last=$(cat "$DR/last-full" 2>/dev/null); isnum "$last" || last=0; since=$((NOW - last))
  if [ "$level" != ok ] && [ "$since" -ge $((LOW_EVERY_H * 3600)) ]; then due="due (free space is $level)"
  elif [ "$since" -ge $((EVERY_H * 3600)) ]; then due="due (daily)"; else due="not due (last $((since / 3600)) h ago)"; fi
  echo "disk: free $(gb "$FREE") GB; level $level; full review $due"; exit 0
fi

# ---- time: every command gets at most what is left of the budget, and a watchdog backs it up
STARTED=$SECONDS TRUNC=0
lim() { local l=$((BUDGET - (SECONDS - STARTED))); [ "$l" -gt "$1" ] && l=$1; [ "$l" -lt 0 ] && l=0; echo "$l"; }
out_of_time() { [ "$(lim 1)" -gt 0 ] && return 1; TRUNC=1; }
T() { # T <seconds> <command...>
  local s; s=$(lim "$1"); shift; [ "$s" -gt 0 ] || return 124
  "$@" & local p=$!; ( sleep "$s"; kill -TERM "$p" 2>/dev/null ) </dev/null >/dev/null 2>&1 & local w=$!
  wait "$p"; local rc=$?; kill "$w" 2>/dev/null; wait "$w" 2>/dev/null; return $rc
}
( sleep $((BUDGET + 30)); kill -TERM $$ 2>/dev/null ) </dev/null >/dev/null 2>&1 & WD=$!
trap 'kill $WD 2>/dev/null' EXIT
trap 'echo "disk: could not check: stopped at the $BUDGET s time limit"; exit 2' TERM
load=$(T 10 sysctl -n vm.loadavg 2>/dev/null | tr -d '{}' | awk '{ print int($1) }')
isnum "$load" || load=$(awk '{ print int($1) }' /proc/loadavg 2>/dev/null); isnum "$load" || cnc "load average"
mvn=$(T 10 ps -A -ww -o args= 2>/dev/null | awk '$1 ~ /\/java$/ && /plexus\.classworlds\.launcher/ { k++ } END { print k + 0 }')
[ "$load" -lt "$MAX_LOAD" ] && [ "$mvn" -lt "$MAX_MVN" ] || cnc "load gate busy (load $load, maven $mvn)"
SAFE_GIT=(git --no-pager --no-optional-locks -c core.fsmonitor=false -c core.hooksPath=/dev/null)
# walk <path> <recent-epoch>: "<kb> <newest mtime> <ok|recent|mount|timeout|gone>", never following
# a link or crossing a file system.
# shellcheck disable=SC2016  # a perl program
WALK='use strict; use warnings; use File::Find ();
my ($p, $recent, $lim) = @ARGV; my ($kb, $mt, $st) = (0, 0, "ok");
my @s0 = lstat($p); if (!@s0 || -l _) { print "0 0 gone\n"; exit 0 } my $dev = $s0[0];
my $done = eval { local $SIG{ALRM} = sub { die "timeout\n" }; alarm $lim;
  File::Find::find({ no_chdir => 1, wanted => sub { my @s = lstat($_) or return;
    if ($s[0] != $dev) { $File::Find::prune = 1; $st = "mount"; return }
    $kb += $s[12] / 2; $mt = $s[9] if $s[9] > $mt;
    die "recent\n" if $recent > 0 && $s[9] >= $recent } }, $p);
  alarm 0; 1 };
alarm 0; $st = ($@ =~ /recent/ ? "recent" : "timeout") unless $done;
printf "%d %d %s\n", $kb, $mt, $st;'
walk() { local l; l=$(lim "$ITEM_S"); [ "$l" -gt 0 ] || { echo "0 0 timeout"; return; }
  nice -n 10 perl -e "$WALK" -- "$1" "$2" "$l" 2>/dev/null || echo "0 0 timeout"; }
# ---- Docker, only through a local socket (DOCKER_HOST, else the current context)
DOCKER=0 DWHY="docker is not installed" MW="" DCTX=""
if command -v docker >/dev/null 2>&1; then
  DCTX=$(T 10 docker context show 2>/dev/null); src="context ${DCTX:-?}"; [ -n "${DOCKER_HOST:-}" ] && src=DOCKER_HOST
  ep=${DOCKER_HOST:-$(T 10 docker context inspect --format '{{.Endpoints.docker.Host}}' -- "$DCTX" 2>/dev/null)}
  case $ep in '') MW="could not read the Docker endpoint ($src)";;
    unix://*) if [ ! -S "${ep#unix://}" ]; then DWHY="no socket at ${ep#unix://}, so Docker is not running"
      elif T 20 docker info --format '{{.ID}}' >/dev/null 2>&1; then DOCKER=1; else MW="Docker did not answer at $ep"; fi;;
    *) MW="the endpoint $ep ($src) is not a local socket; unset DOCKER_HOST or run docker context use with a local one";; esac
  [ -n "$MW" ] && DWHY=$MW
fi
# ---- in use: open files and folders (lsof), command lines (ps), running containers' mounts.
# PROC_WHY says why that evidence is missing; rows are still listed, with a warning.
PATS=(-e "$MAIN"); [ -n "$SR" ] && PATS=(-e "$MAIN" -e "$SR" -e "${SR#/private}")
INUSE="" PROC_WHY="" mo=""
if ! command -v lsof >/dev/null 2>&1; then PROC_WHY="lsof is not installed"
elif ! lo=$(T 60 lsof -nP -Fn -u "$UIDN" 2>/dev/null); then PROC_WHY="lsof failed"
elif [ -z "$lo" ]; then PROC_WHY="lsof printed nothing"
elif ! pl=$(T 30 ps -A -ww -o args= 2>/dev/null) || [ -z "$pl" ]; then PROC_WHY="ps failed"
else
  # shellcheck disable=SC2086  # container ids: one word each
  [ "$DOCKER" = 1 ] && { { ids=$(T 20 docker ps -q --no-trunc 2>/dev/null) && { [ -z "$ids" ] \
    || mo=$(T 30 docker inspect -f '{{range .Mounts}}{{.Source}}{{"\n"}}{{end}}' $ids 2>/dev/null); }; } \
    || MW="docker could not list running containers' mounts"; }
  INUSE=$({ sed -n 's/^n//p' <<<"$lo"; printf '%s\n' "$pl" "$mo"; } | grep -F "${PATS[@]}" | sort -u)
fi
[ -n "$MW" ] && [ -z "$PROC_WHY" ] && PROC_WHY="container mounts are unknown: $MW"
busy() { local q; for q in "$1" "${1#/private}"; do P=$q awk 'BEGIN { p = ENVIRON["P"]; n = length(p) }
  { s = $0; while ((i = index(s, p)) > 0) { c = substr(s, i + n, 1); if (c == "" || c !~ /[A-Za-z0-9._-]/) { f = 1; exit }
    s = substr(s, i + 1) } } END { exit !f }' <<<"$INUSE" && return 0; done; return 1; }
NAMED=$(for c in "$MAIN"/.tmp/project-health/claims/*/* "$MAIN/.tmp/active-worktree"; do [ -f "$c" ] && head -c 65536 -- "$c"; done)
named() { grep -qwF -e "$1" <<<"$NAMED"; }
lc() { printf %s "$1" | tr '[:upper:]' '[:lower:]'; }
odd() { case $1 in *[[:cntrl:]]*) return 0;; esac; return 1; }
disp() { local s=$1; case $s in "$MAIN"/*) s="<main>${s#"$MAIN"}";; "$SR"/*) [ -n "$SR" ] && s="<scratch>${s#"$SR"}";; esac
  case $s in "$HOME"/*) s="~${s#"$HOME"}";; esac; printf %s "$s" | LC_ALL=C tr -c '[:print:]' '?' | sed 's/|/\\|/g'; }
sq() { printf "'%s'" "$(printf %s "$1" | sed "s/'/'\\\\''/g")"; }
ROWS="" CMDS="" KEPT="" n=0 kb=0 rkb=0
kept() { KEPT="$KEPT$1"$'\n'; }
row() { # row <category> <kb or -> <age> <item> <why unused> <would be lost> <command>
  local size="?" why=$5; n=$((n + 1)); isnum "$2" && { kb=$((kb + $2)); size="$(gb "$2") GB"; }
  [ -n "$PROC_WHY" ] && why="$why; not checked for running processes"
  ROWS="$ROWS$(printf '| %s | %s | %s | %s | %s | %s |' "$1" "$size" "$3" "$(disp "$4")" "$why" "$(disp "$6")")"$'\n'
  if odd "$4" || odd "$7"; then CMDS="$CMDS$n. (by hand: the name has control characters)"$'\n'; else CMDS="$CMDS$n. $7"$'\n'; fi
}
# ---- repo_loss <work tree or git dir> [wt]: "<commits> <stash> <staged> <changed or untracked>
# <ignored, not build output> <operation>". Commits from HEAD, every ref and the reflogs on no
# remote (wt: not on origin/master by patch id). "unknown" if git cannot answer or config could run a command.
repo_loss() {
  local p=$1 g gd cd c s=0 a=0 m=0 i=0 op=- f
  if [ -e "$p/.git" ]; then g=("${SAFE_GIT[@]}" -C "$p"); else g=("${SAFE_GIT[@]}" --git-dir "$p"); fi
  gd=$(T 20 "${g[@]}" rev-parse --absolute-git-dir --path-format=absolute --git-common-dir 2>/dev/null) || { echo unknown; return; }
  cd=${gd#*$'\n'} gd=${gd%%$'\n'*}
  grep -qiE '^((filter|include|includeif)\.|extensions\.worktreeconfig$)' \
    <<<"$(git config --file "$cd/config" --name-only --list 2>/dev/null)" && { echo unknown; return; }
  if [ "${2:-}" = wt ]; then c=$(T 30 "${g[@]}" cherry origin/master HEAD 2>/dev/null) || { echo unknown; return; }; c=$(grep -c '^+' <<<"$c")
  else c=$(T 30 "${g[@]}" rev-list --count --all --reflog --not --remotes 2>/dev/null)
    if "${g[@]}" rev-parse -q --verify refs/stash >/dev/null 2>&1; then s=$(T 20 "${g[@]}" rev-list --walk-reflogs --count refs/stash 2>/dev/null); fi; fi
  if ! isnum "$c" || ! isnum "$s"; then echo unknown; return; fi
  if [ -e "$p/.git" ]; then
    a=$(T 30 "${g[@]}" diff-index -z --cached --name-only HEAD -- 2>/dev/null | tr -cd '\0' | wc -c) || { echo unknown; return; }
    m=$(T 30 "${g[@]}" ls-files -z -m -o --exclude-standard 2>/dev/null | tr -cd '\0' | wc -c) || { echo unknown; return; }
    i=$(T 30 "${g[@]}" ls-files -z -o -i --exclude-standard --directory 2>/dev/null | tr '\0' '\n' \
        | awk '!/(^|\/)(target|node_modules)\/$|(^|\/)\.DS_Store$/ { k++ } END { print k + 0 }') || { echo unknown; return; }
  fi
  for f in rebase-merge rebase-apply MERGE_HEAD CHERRY_PICK_HEAD REVERT_HEAD BISECT_LOG; do [ -e "$gd/$f" ] && op=${f%%_*}; done
  echo "$c $s $((a)) $((m)) $i $op"
}
zero() { R_N=0 R_W=0 R_C=0 R_S=0 R_A=0 R_M=0 R_I=0 R_U=0; }
scan_repos() { # <dir>: add up the registered worktrees in it, and every repository in it found
  local r p c s a m i op rc="" x   # by content: a .git, or a HEAD beside objects/ and refs/
  for x in "${WT[@]}"; do case $x in "$1"/*|"${1#/private}"/*) R_W=$((R_W + 1));; esac; done
  while IFS= read -r -d '' r; do
    case $r in $'\001'*) rc=${r#?}; continue;; */.git) p=${r%/.git};; *) p=${r%/HEAD}; [ -d "$p/objects" ] && [ -d "$p/refs" ] || continue;; esac
    R_N=$((R_N + 1)); [ $R_N -gt 20 ] && { R_U=1; rc=0; break; }
    read -r c s a m i op <<<"$(repo_loss "$p")"
    if [ "$c" = unknown ]; then R_U=1; else R_C=$((R_C + c)) R_S=$((R_S + s)) R_A=$((R_A + a)) R_M=$((R_M + m)) R_I=$((R_I + i)); fi
  done < <(T "$ITEM_S" find "$1" -xdev \( -name .git -prune -print0 \) -o \( -type f -name HEAD -print0 \) 2>/dev/null; printf '\001%d\0' $?)
  [ "$rc" = 0 ] || R_U=1
}
repos_text() { [ $R_U = 1 ] && printf 'unknown, look before deleting; at least: '
  printf '%d registered worktree(s); %d repo(s) with %d commit(s) on no remote, %d stash entr(ies), %d staged, %d changed or untracked and %d ignored item(s) that are not build output' \
    $R_W $R_N $R_C $R_S $R_A $R_M $R_I; }
# ---- worktrees: build output after 24 h unused, the whole worktree after 72 h
WT=() WT_LOCK=()
while IFS= read -r -d '' line; do case $line in
  "worktree "*) WT[${#WT[@]}]=${line#worktree } WT_LOCK[${#WT_LOCK[@]}]="";; locked*) WT_LOCK[${#WT_LOCK[@]} - 1]=locked;; esac
done < <(T 60 git -C "$MAIN" worktree list --porcelain -z 2>/dev/null)
[ ${#WT[@]} -gt 0 ] || cnc "git worktree list"
build_dirs() { # target/ beside a tracked pom.xml and node_modules/ beside a tracked package.json, not under .tmp/
  local f; while IFS= read -r -d '' f; do case /$f in */.tmp/*) continue;; */pom.xml) printf '%s\0' "${f%pom.xml}target";;
    *) printf '%s\0' "${f%package.json}node_modules";; esac
  done < <(T 60 "${SAFE_GIT[@]}" -C "$1" ls-files -z -- ':(glob)**/pom.xml' ':(glob)**/package.json' 2>/dev/null); }
for k in "${!WT[@]}"; do
  out_of_time && break
  w=${WT[$k]} b=$(lc "${WT[$k]##*/}")
  in_wt_root "$w" || continue  # a link or a missing folder walks as "gone"
  case $b in rehearse-release*|embargo*|periodic-*) kept "worktree: release rehearsal, embargo or periodic"; continue;; esac
  if busy "$w" || [ -n "${WT_LOCK[$k]}" ] || [ "$w" = "$TOP" ] || named "${w##*/}"; then kept "worktree: in use, claimed, locked or this session's"; continue; fi
  read -r W_KB W_MT st <<<"$(walk "$w" $((NOW - BUILD_H * 3600)))"
  [ "$st" = ok ] || { kept "worktree: used in the last $BUILD_H h, or not measured"; continue; }
  cmd="" bkb=0 nb=0; zero
  while IFS= read -r -d '' e; do
    [ -d "$w/$e" ] || continue; "${SAFE_GIT[@]}" -C "$w" check-ignore -q -- "$e/" 2>/dev/null || continue  # refuses a path through a link
    read -r ekb _ _ <<<"$(walk "$w/$e" 0)"; bkb=$((bkb + ekb)) nb=$((nb + 1)) cmd="$cmd $(sq "$w/$e")"; scan_repos "$w/$e"
  done < <(build_dirs "$w")
  why="$nb ignored build folder(s), unused for $BUILD_H h"
  if [ "$R_U$R_W$R_C$R_S$R_A$R_M$R_I" = 0000000 ]; then rkb=$((rkb + bkb)); else why="$why; not counted as rebuildable: a repository inside has work, or is unknown"; fi
  [ $nb -gt 0 ] && row build "$bkb" "$(ago "$W_MT")" "$w" "$why" \
    "everything in them; inside: $(repos_text)" "rm -rf --$cmd"
  [ "$W_MT" -lt $((NOW - IDLE_H * 3600)) ] || continue
  read -r c _ a m i op <<<"$(repo_loss "$w" wt)"
  lost="$c commit(s) not on origin/master, $a staged, $m changed or untracked, $i ignored item(s) that are not build output"
  [ "$op" = - ] || lost="$lost; a $op in progress"; [ "$c" = unknown ] && lost="unknown, look before deleting"
  row worktree "$W_KB" "$(ago "$W_MT")" "$w" "no process, claim or lock; unchanged for $IDLE_H h" "$lost" "git -C $(sq "$MAIN") worktree remove $(sq "$w")"
done
# ---- scratch: each session scratchpad, and each folder of the main checkout's .tmp
PROTECT='(^|[^a-z])(reports?|plans?|embargo(es)?|push(es)?|decisions?|backups?|archived?|worktrees?|handoffs?|advisor(y|ies)|ghsa)([^a-z]|$)'
scratch_item() {
  local d=$1 s mt st nf; out_of_time && return
  if busy "$d"; then kept "scratch: in use by a process"; return; fi
  named "${d##*/}" && { kept "scratch: named in a plan or claim"; return; }
  read -r s mt st <<<"$(walk "$d" $((NOW - IDLE_H * 3600)))"
  [ "$st" = ok ] || { kept "scratch: changed in the last $IDLE_H h, or not measured"; return; }
  zero; scan_repos "$d"
  nf=$(T "$ITEM_S" find "$d" -xdev -type f -not -path '*/.git/*' -print0 2>/dev/null | tr -cd '\0' | wc -c) || R_U=1
  row scratch "$s" "$(ago "$mt")" "$d" "no process or claim; unchanged for $IDLE_H h" "$(repos_text); $((nf)) file(s)" "rm -rf -- $(sq "$d")"
}
if [ -n "$SR" ]; then for d in "$SR"/s/*; do [ -d "$d" ] && scratch_item "$d"; done; fi
for d in "$MAIN"/.tmp/*/; do
  d=${d%/} b=$(lc "${d##*/}")
  case $b in worktrees|project-health|jtmp|agent-activity) continue;; esac
  [[ $b =~ $PROTECT ]] && { kept "scratch: a report, plan, embargo or decision folder"; continue; }
  scratch_item "$d"
done
# ---- docker: stopped containers, images and volumes of this project, and old build cache
US=$'\037' VOTHER=0
size_kb() { awk -v s="$1" 'BEGIN { n = s + 0; u = tolower(s); sub(/^[0-9.]+/, "", u)
  printf "%d", n * ((u ~ /^t/) ? 1073741824 : (u ~ /^g/) ? 1048576 : (u ~ /^m/) ? 1024 : (u ~ /^k/) ? 1 : 1 / 1024) }'; }
if [ "$DOCKER" = 1 ] && ! out_of_time; then
  while IFS=$US read -r id name state image status tc hash comp; do
    case $state in exited|dead|created) ;; *) continue;; esac
    case "$name $image" in mockserver*|*" mockserver/"*|*" mockserver-"*|*" testcontainers/"*|*" localhost/testcontainers/"*) ;; *) [ "$tc" = true ] || continue;; esac
    why="${comp:+a compose container, }${hash:+a reusable Testcontainers container, }$([ "$tc" = true ] && echo "Testcontainers, ")$status"
    row docker-container - "-" "${id:0:12} ($name)" "$why" "its writable layer" "docker container rm -- ${id:0:12}"
  done < <(T 30 docker ps -a --no-trunc --format "$(printf '{{.%s}}\037' ID Names State Image Status 'Label "org.testcontainers"' \
    'Label "org.testcontainers.hash"' 'Label "com.docker.compose.project"')" 2>/dev/null)
  while IFS=$US read -r id repo tag since size; do
    case $repo in '<none>'|mockserver/*|mockserver-*|testcontainers/*|localhost/testcontainers/*) ;; *) continue;; esac
    ref=$id; [ "$repo" != '<none>' ] && [ "$tag" != '<none>' ] && ref="$repo:$tag"
    [ "$ref" != "$id" ] && git -C "$TOP" grep -qIF -e "$ref" 2>/dev/null && continue
    row docker-image "$(size_kb "$size")" "$since" "$ref" "untagged, or a project tag the repository does not name" \
      "the image (docker refuses while a container uses it); pull or build it again" "docker image rm -- $(sq "$ref")"
  done < <(T 30 docker images --no-trunc --format "{{.ID}}$US{{.Repository}}$US{{.Tag}}$US{{.CreatedSince}}$US{{.Size}}" 2>/dev/null)
  while IFS=$US read -r v tc; do [ -n "$v" ] || continue   # ours: a mockserver name or a Testcontainers label
    case $v in mockserver*) ;; *) [ "$tc" = true ] || { VOTHER=$((VOTHER + 1)); continue; };; esac
    row docker-volume - "-" "$v" "no container uses it" "everything stored in it" "docker volume rm -- $(sq "$v")"
  done < <(T 30 docker volume ls -f dangling=true --format "{{.Name}}$US{{.Label \"org.testcontainers\"}}" 2>/dev/null)
  if grep -qE '^Driver: +docker$' <<<"$(T 20 docker buildx inspect -- "$DCTX" 2>/dev/null)"; then
    ckb=$(T 60 docker buildx du --builder "$DCTX" --format '{{.Size}}\t{{.LastUsedAt}}\t{{.Reclaimable}}' 2>/dev/null \
      | awk -F '\t' -v d="$DOCKER_D" '$3 == "true" && ($2 ~ /(month|year)s? ago/ || ($2 ~ /weeks? ago/ && ($2 + 0) * 7 >= d) || ($2 ~ /days? ago/ && $2 + 0 >= d)) { print $1 }' \
      | while read -r s; do size_kb "$s"; echo; done | awk '{ t += $1 } END { print t + 0 }')
    isnum "$ckb" && [ "$ckb" -gt 0 ] && rkb=$((rkb + ckb)) && row docker-cache "$ckb" "over $DOCKER_D d" "build cache of $DCTX" "unused for $DOCKER_D d" \
      "cached layers; the next build is slower" "docker buildx prune --builder $(sq "$DCTX") --filter until=$((DOCKER_D * 24))h"
  fi
fi
caches=""
for c in .m2/repository .m2/wrapper .npm .gradle/caches .cargo/registry go/pkg/mod .nuget/packages .gem .cache/{pip,ms-playwright} Library/Caches/{pip,ms-playwright,Yarn}; do
  out_of_time && break; [ -d "$CACHE_HOME/$c" ] && [ ! -L "$CACHE_HOME/$c" ] || continue
  read -r ckb _ cst <<<"$(walk "$CACHE_HOME/$c" 0)"; caches="$caches~/$c $(gb "$ckb") GB$([ "$cst" = ok ] || echo "+"); "
done
if [ -L "$DR/last-full" ]; then NOTE="Not recorded: $DR/last-full is a link, so the next --check finds the review due."
elif mkdir -p "$DR" 2>/dev/null && [ "$(cd "$DR" && pwd -P)" = "$DR" ]; then date +%s > "$DR/last-full"; fi

echo "Free: $(gb "$FREE") GB ($level; low below $LOW_GB GB, critical below $CRIT_GB GB)"
[ -n "$PROC_WHY" ] && echo "Not checked for running processes: $PROC_WHY. Check that nothing uses an item before running its command."
[ -n "${NOTE:-}" ] && echo "$NOTE"
[ "$VOTHER" -gt 0 ] && echo "Not listed: $VOTHER unused Docker volume(s) of other projects or without a name this project uses."
[ "$DOCKER" = 1 ] || echo "Docker not checked: $DWHY."; [ "$TRUNC" = 1 ] && echo "Stopped at the $BUDGET s time limit: later items were not reviewed."
printf '\nFor the owner (this review removes nothing): %s item(s), %s GB. Sizes are upper bounds.\n' "$n" "$(gb $kb)"
[ -n "$ROWS" ] && printf '%s\n%s\n%s\nCommands for the owner (not run):\n%s' '| Category | Size | Age | Item | Why it looks unused | What would be lost |' \
  '|---|---|---|---|---|---|' "$ROWS" "$CMDS"
echo; [ -n "$KEPT" ] && { echo "Kept:"; printf %s "$KEPT" | sort | uniq -c | sed 's/^ */  /'; }; [ -n "$caches" ] && echo "Package caches (size only): $caches"
echo "disk: free $(gb "$FREE") GB ($level); owner: $n item(s), $(gb $kb) GB, of which $(gb $rkb) GB rebuildable; nothing removed"
