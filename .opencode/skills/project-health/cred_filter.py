"""project-health: read a `bk api .../jobs/<id>/log` JSON (stdin) of the release credential gate.

Prints only each probe-table row's status, REQ/opt, label and secret id (tab-separated), and the
credential label of each WARNING line. A label or secret id prints only when it is in the
CREDENTIALS catalogue of scripts/release/check-release-credentials.sh in this checkout, otherwise
`<other>`, so no free text from the log leaves this filter. The note under each row and the
`AWS session OK: arn:...` line never do either. Exit 2 if the catalogue cannot be read.
Run: python3 -I cred_filter.py
"""
import sys, json, os, re

ROW = re.compile(r"^\S (VALID|VALID\(SHAPE\)|REJECTED|MALFORMED|ABSENT|DENIED|INDETERMINATE) +(REQ|opt) ")
CATALOGUE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
                         "scripts", "release", "check-release-credentials.sh")


def catalogue():
    """(secret id, label) pairs from the CREDENTIALS=( ... ) array: "<id>|<req>|<probe>|<label>"."""
    with open(CATALOGUE, encoding="utf-8") as f:
        block = re.search(r"^CREDENTIALS=\(\n(.*?)^\)", f.read(), re.S | re.M)
    pairs = set()
    for m in re.finditer(r'^\s*"([^"|]+)\|[01]\|[^"|]+\|([^"|]+)"\s*$', block.group(1) if block else "", re.M):
        pairs.add((m.group(1), m.group(2)))
    if not pairs:
        raise ValueError("empty catalogue")
    return pairs


def main():
    try:
        pairs = catalogue()
    except (OSError, ValueError):
        print("could not check: credential catalogue unreadable")
        return 2
    labels = {label for _, label in pairs}
    log = re.sub(r"\x1b\[[0-9;]*[A-Za-z]|\x1b?_bk;t=\d+\x07?|[\x07\r]", "", json.load(sys.stdin).get("content", ""))
    for line in log.splitlines():
        m = ROW.match(line)
        if m:
            rest = re.split(r" {2,}", line[m.end():].strip())
            label, sid = rest if len(rest) == 2 and (rest[1], rest[0]) in pairs else ("<other>", "<other>")
            print("\t".join([m.group(1), m.group(2), label, sid]))
        elif line.startswith("--- :x: WARNING: ") and not re.match(r"\d+ optional capability", line[17:]):
            label = line[17:].split(":", 1)[0]
            print("WARNING\t\t" + (label if label in labels else "<other>"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
