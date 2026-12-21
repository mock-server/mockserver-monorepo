"""project-health: project `gh issue|pr list --json ...` (stdin) to safe fields, one JSON line per item.

No body or comment text leaves this filter: it reports only a security-keyword boolean and whether
staff replied. Bodies written by bots are not scanned. Run: python3 -I issue_filter.py
"""
import sys, json, re

K = re.compile(r"(?i)\b(security|CVE-\d{4}-\d{4,}|GHSA(-[a-z0-9]{4}){3}|vulnerab\w*|exploit\w*|(path|directory) traversal"
               r"|RCE|remote code|code execution|XSS|CSRF|SSRF|XXE|ReDoS|DoS|denial of service|open redirect|deseriali[sz]\w*"
               r"|(auth\w*|sandbox) bypass\w*|(credential|secret|token)s? (leak|expos)\w*|privilege escalation"
               r"|arbitrary (file|code|command)\w*|prototype pollution|external entit(y|ies)|unauthori[sz]ed access)\b"
               r"|(?<!dependency )\binject(ion|ions|ed|able)\b")
STAFF = {"OWNER", "MEMBER", "COLLABORATOR"}
BOTS = {"dependabot", "github-actions", "snyk-bot", "renovate"}


def bot(a):
    login = (a or {}).get("login", "")
    return (a or {}).get("is_bot") or login.startswith("app/") or login.endswith("[bot]") or login in BOTS


def main():
    for i in json.load(sys.stdin):
        c = (i.get("comments") or []) + (i.get("reviews") or [])
        text = " ".join([i["title"]] + [x.get("body") or "" for x in [i] + c if not bot(x.get("author"))])
        print(json.dumps({"n": i["number"], "title": i["title"], "url": i.get("url"),
                          "created": i.get("createdAt"), "updated": i.get("updatedAt"),
                          "labels": [l["name"] for l in i.get("labels") or []],
                          "security_keyword": bool(K.search(text)),
                          "staff_reply": any(x.get("authorAssociation") in STAFF for x in c)}))


if __name__ == "__main__":
    main()
