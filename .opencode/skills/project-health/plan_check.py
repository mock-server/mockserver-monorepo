"""project-health: read-only mechanical checks of a plan file.

Run: python3 -I plan_check.py [--programme] <plan> <git-dir> [<ref>]   (<ref> defaults to origin/master)
Prints one line per problem, or "ok: N landed, M held"; exits 0 clean, 1 problems, 2 "could not check: ...".
- integrity: one "# " title, each "## "/"### " heading once, every ``` or ~~~ fence closed, none
  opened under a Held or Landed heading, and no Held or Landed heading inside a fence; lines end at
  \n, \r\n or a lone \r, as CommonMark does, and at no other separator; with
  --programme also a Landed and a Held section, and exactly one END line, the last non-blank one
- landed: every commit id under a "Landed" heading is on <ref>
- held: every table under a "Held" heading has one Commit column and no id in its header, and
  every data row has a plain id (no ~, ^, @ or .. after it) in its Commit column, each a
  local commit on no fetched remote-tracking ref or tag; an id under Held outside a table is
  reported. refs/ci/* is not fetched, so leak.sh stays the authoritative leak check.
A heading is up to 3 spaces, then # to ###, then a space or tab. A "###" heading keeps its "##"
section unless it names a section itself. Ids are 7 to 40 hex
characters, either case: any in a Commit cell; elsewhere with a digit, and not an 8-digit date.
An id counts only if git resolves it to a commit whose full id starts with it, never a ref name.
Tested by .buildkite/scripts/test/project-health-leak-check-test.sh.
"""
import re
import subprocess
import sys

END = "<!-- end of plan -->"
EDGE = r"(?<![0-9A-Za-z])%s(?![0-9A-Za-z])"
ANY_ID = re.compile(EDGE % r"[0-9a-f]{7,40}", re.I)
TEXT_ID = re.compile(EDGE % r"(?=[0-9a-f]*[0-9])(?!(?:19|20)\d\d(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])(?![0-9A-Za-z]))[0-9a-f]{7,40}", re.I)
HEADING = re.compile(r"^ {0,3}(#{1,3})[ \t]+(.*?)[ \t]*$")
SECTION = re.compile(r"^(?:[\d.]+[ \t]+)?(landed|held)\b", re.I)
REVISION = re.compile(r"^(?:[~^@]|\.\.)")
FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})")
SEPARATOR = re.compile(r"^:?-+:?$")


class GitError(Exception):
    pass


def git(gd, *args):
    try:
        r = subprocess.run(["git", "--git-dir", gd, *args], capture_output=True, text=True)
    except OSError:
        raise GitError()
    return r.returncode, r.stdout.strip()


def commit(gd, sha):
    rc, full = git(gd, "rev-parse", "--verify", "-q", sha + "^{commit}")
    return full if rc == 0 and full.startswith(sha) else None


def check(lines, gd, ref, programme):
    out, seen, kinds, titles, fence = [], set(), set(), 0, None
    kind2 = kind3 = col = None
    row, landed, held = 0, 0, 0
    for line in lines:
        kind = kind3 or kind2
        f = FENCE.match(line)
        h = HEADING.match(line)
        if fence:
            if f and f.group(1)[0] == fence[0] and len(f.group(1)) >= len(fence) and not line[f.end():].strip():
                fence = None
            elif h and len(h.group(1)) > 1 and SECTION.match(h.group(2)):
                out.append("section heading inside a code fence: " + line[:80])
            row = 0
            continue
        if f and not (f.group(1)[0] == "`" and "`" in line[f.end():]):
            fence, row = f.group(1), 0
            if kind:
                out.append("code fence under %s: %s" % (kind.capitalize(), line[:80]))
            continue
        if not line.startswith("|"):
            row = 0
        if h and len(h.group(1)) == 1:
            titles += 1
        elif h:
            key = (len(h.group(1)), h.group(2))
            if key in seen:
                out.append("duplicate heading: " + line[:80])
            seen.add(key)
            m = SECTION.match(h.group(2))
            found = m.group(1).lower() if m else None
            if len(h.group(1)) == 2:
                kind2, kind3 = found, None
            else:
                kind3 = found
            kinds.add(kind3 or kind2)
            col = None
        elif kind == "landed":
            for sha in TEXT_ID.findall(line):
                landed += 1
                full = commit(gd, sha.lower())
                rc = git(gd, "merge-base", "--is-ancestor", full, ref)[0] if full else 2
                if rc:
                    out.append(("not landed: " if rc == 1 else "unknown commit in Landed: ") + sha)
        elif kind == "held" and line.startswith("|"):
            cells = [c.strip() for c in re.split(r"(?<!\\)\|", line.strip().strip("|"))]
            row += 1
            if row == 1:
                low = [c.lower() for c in cells]
                col = low.index("commit") if "commit" in low else None
                if col is None:
                    out.append("held table without a Commit column: " + line[:80])
                elif low.count("commit") > 1:
                    out.append("held table with more than one Commit column: " + line[:80])
                out += ["held id outside a table: " + sha for sha in TEXT_ID.findall(line)]
            elif row == 2 and all(SEPARATOR.match(c) for c in cells):
                pass
            elif col is not None:
                found = list(ANY_ID.finditer(cells[col])) if col < len(cells) else []
                ids = [m.group(0) for m in found]
                if not ids:
                    out.append("held row without a commit: " + line[:60])
                if any(REVISION.match(cells[col][m.end():]) for m in found):
                    out.append("held commit is not a plain id: " + cells[col][:60])
                for sha in ids:
                    held += 1
                    full = commit(gd, sha.lower())
                    if not full:
                        out.append("held commit missing or ambiguous: " + sha)
                        continue
                    rc, refs = git(gd, "for-each-ref", "--count=1", "--contains", full, "refs/remotes", "refs/tags")
                    if rc:
                        out.append("could not check held commit: " + sha)
                    elif refs:
                        out.append("held commit on a remote ref: " + sha)
        elif kind == "held":
            out += ["held id outside a table: " + sha for sha in TEXT_ID.findall(line)]
    if fence:
        out.append("unclosed code fence")
    if titles != 1:
        out.append("title count: %d" % titles)
    if programme:
        out += ["no %s section" % k.capitalize() for k in ("landed", "held") if k not in kinds]
        ends = sum(1 for l in lines if l.strip() == END)
        if ends > 1:
            out.append("end marker appears %d times" % ends)
        if next((l.strip() for l in reversed(lines) if l.strip()), "") != END:
            out.append("no end marker: truncated, or not yet marked")
    return out, landed, held


def main():
    args = sys.argv[1:]
    programme = args[:1] == ["--programme"]
    args = args[1:] if programme else args
    if len(args) not in (2, 3):
        print("could not check: usage")
        return 2
    plan, gd = args[0], args[1]
    ref = args[2] if len(args) == 3 else "origin/master"
    try:
        with open(plan, encoding="utf-8", newline="") as f:
            lines = re.split(r"\r\n|\r|\n", f.read())
    except (OSError, UnicodeDecodeError):
        print("could not check: plan unreadable")
        return 2
    try:
        if git(gd, "rev-parse", "--verify", "-q", ref + "^{commit}")[0]:
            print("could not check: no " + ref)
            return 2
        out, landed, held = check(lines, gd, ref, programme)
    except GitError:
        print("could not check: git")
        return 2
    print("\n".join(out) or "ok: %d landed, %d held" % (landed, held))
    return 1 if out else 0


if __name__ == "__main__":
    sys.exit(main())
