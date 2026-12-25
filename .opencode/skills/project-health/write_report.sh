#!/usr/bin/env bash
# project-health periodic-review report writer.
#   write_report.sh [--redact-aws] <path> < report   create the one report file, print "written"
#   write_report.sh --filter < text                  print text with AWS ids masked, write nothing
# <path> must be <main checkout>/.tmp/project-health/periodic/<id>/<YYYY-MM-DD>.md in an existing,
# canonical folder, must not exist, and must not belong to an owner-run review. Anything else prints "refused: <reason>" and exits 1.
# Tested by .buildkite/scripts/test/project-health-leak-check-test.sh.
set -uo pipefail -o noclobber

redact() { perl -pe 's/\x1b_bk;t=\d+\x07//g; s/\x1b\[[0-9;]*[A-Za-z]//g; tr/\a//d; s/arn:aws\S*/<arn>/g; s/(?<![0-9])[0-9]{12}(?![0-9])/<acct>/g'; }
redact_aws() { redact | perl -pe 's/\b(?:i|vol|snap|ami|eni|sg|subnet|vpc|eipalloc|igw|nat|rtb|lt)-[0-9a-f]{8,17}\b/<id>/g; s/\b(?:AKIA|ASIA)[0-9A-Z]{16}\b/<key>/g; s/\bZ[0-9A-Z]{10,32}\b/<zone>/g; s/\bE[0-9A-Z]{12,14}\b/<dist>/g'; }
refuse() { echo "refused: $1"; exit 1; }

[ "${1:-}" = --filter ] && { [ $# -eq 1 ] || refuse usage; redact_aws; exit; }
filter=redact
[ "${1:-}" = --redact-aws ] && { filter=redact_aws; shift; }
[ $# -eq 1 ] || refuse usage
p=$1

unset GIT_DIR GIT_COMMON_DIR GIT_WORK_TREE
common=$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null) || refuse "not in a repository"
MAIN=$(cd "$common/.." && pwd -P) || refuse "no main checkout"
r=${p#"$MAIN"/.tmp/project-health/periodic/}
[ "$r" != "$p" ] || refuse "not under the main checkout's .tmp/project-health/periodic/"
[[ $r =~ ^[a-z0-9-]+/[0-9]{4}-[0-9]{2}-[0-9]{2}\.md$ ]] || refuse "name is not <id>/<YYYY-MM-DD>.md"
case ${r%%/*} in deps-health|practice-refresh|infra-drift|ui-review) refuse "owner-run review";; esac
d=${p%/*}
[ "$(cd "$d" 2>/dev/null && pwd -P)" = "$d" ] || refuse "folder missing, symlinked or not canonical"
[ -L "$p" ] && refuse "report already exists"
[ -e "$p" ] && [ ! -f "$p" ] && refuse "report already exists"
# noclobber's exclusive open is the check for a regular file, so rm only ever removes a file this run created.
{ exec 3>"$p"; } 2>/dev/null || refuse "cannot create report"
"$filter" >&3 || { exec 3>&-; rm -f "$p"; refuse "write failed"; }
exec 3>&-
[ -s "$p" ] || { rm -f "$p"; refuse "empty report"; }
echo written
