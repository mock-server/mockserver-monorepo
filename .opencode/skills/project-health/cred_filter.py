"""project-health: read a `bk api .../jobs/<id>/log` JSON (stdin) of the release credential gate.

Prints only each probe-table row's status, REQ/opt, label and secret id (tab-separated), and the
credential label of each WARNING line. The note under each row and the `AWS session OK: arn:...`
line never leave this filter. Run: python3 -I cred_filter.py
"""
import sys, json, re

ROW = re.compile(r"^\S (VALID|VALID\(SHAPE\)|REJECTED|MALFORMED|ABSENT|DENIED|INDETERMINATE) +(REQ|opt) ")


def main():
    log = re.sub(r"\x1b\[[0-9;]*[A-Za-z]|\x1b?_bk;t=\d+\x07?|[\x07\r]", "", json.load(sys.stdin).get("content", ""))
    for line in log.splitlines():
        if ROW.match(line):
            print("\t".join(re.split(r" {2,}", line[2:].strip())[:4]))
        elif line.startswith("--- :x: WARNING: ") and not re.match(r"\d+ optional capability", line[17:]):
            print("WARNING\t\t" + line[17:].split(":", 1)[0])


if __name__ == "__main__":
    main()
