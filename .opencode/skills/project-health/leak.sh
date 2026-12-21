#!/usr/bin/env bash
# project-health embargo leak check. Usage: leak.sh <git-dir> <shas-file>
# Prints "leak=0" or "leak=1", preceded by a "could not check: ..." line for anything it
# could not verify; never prints a SHA. Tested by .buildkite/scripts/test/project-health-leak-check-test.sh.
set -u
G=$1; leak=0; nc=0
git --git-dir="$G" rev-parse --git-dir >/dev/null 2>&1 || { echo "could not check: no repository"; exit 0; }
[ -n "$(git --git-dir="$G" remote)" ] || { echo "could not check: no remotes"; exit 0; }
[ -r "$2" ] && while read -r c; do [ -n "$c" ] && nc=$((nc+1)); done < "$2"
[ "$nc" -gt 0 ] || { echo "could not check: no frozen SHAs"; exit 0; }
for r in $(git --git-dir="$G" remote); do
  out=$(git --git-dir="$G" ls-remote "$r" 2>/dev/null) &&
  git --git-dir="$G" fetch --quiet --no-tags "$r" "+refs/*:refs/leakcheck/$r/all/*" 2>/dev/null \
    || { echo "could not check: $r"; continue; }
  while read -r c; do
    [ -n "$c" ] || continue
    git --git-dir="$G" cat-file -e "$c^{commit}" 2>/dev/null || { echo "could not check: frozen SHA missing locally"; continue; }
    grep -qF "$c" <<<"$out" && leak=1
    [ -n "$(git --git-dir="$G" for-each-ref --contains "$c" "refs/leakcheck/$r")" ] && leak=1
    for ref in $(git --git-dir="$G" for-each-ref --format='%(refname)' "refs/leakcheck/$r/all/heads" "refs/leakcheck/$r/all/ci"); do
      [ -n "$(git --git-dir="$G" cherry "$ref" "$c" "$c^" 2>/dev/null | grep '^-')" ] && leak=1
    done
  done < "$2"
done
echo "leak=$leak"
