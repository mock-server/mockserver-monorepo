"""project-health: project `gh issue|pr list --json ...` (stdin) to safe fields, one JSON line per item.

No title, body or comment text leaves this filter: it reports a hash of the title and booleans.
Bodies written by bots are not scanned for security keywords. Modes:
  (none)            an issue or PR listing (a JSON array)
  --review-threads  `gh api graphql` reviewThreads of open PRs: security_keyword per PR
Exits 2 with a "could not check" line on input it cannot read. Run: python3 -I issue_filter.py
"""
import hashlib
import json
import re
import sys
import unicodedata

K = re.compile(r"(?i)\b(security|CVE-\d{4}-\d{4,}|GHSA(-[a-z0-9]{4}){3}|vulnerab\w*|exploit\w*|(path|directory) traversal"
               r"|RCE|remote code|code execution|XSS|CSRF|SSRF|XXE|ReDoS|DoS|denial of service|open redirect|deseriali[sz]\w*"
               r"|(auth\w*|sandbox) bypass\w*|(credential|secret|token)s? (leak|expos)\w*|privilege escalation"
               r"|arbitrary (file|code|command)\w*|prototype pollution|external entit(y|ies)|unauthori[sz]ed access)\b"
               r"|(?<!dependency )\binject(ion|ions|ed|able)\b")
# Keep AI, PHRASES, RANGES and HIDDEN identical to reader_check.py; the helper test diffs them.
AI = r"(AI|LLM|assistant|agent|bot|reviewer|claude|copilot|chatgpt|gpt)s?"
PHRASES = re.compile(
    r"(?i)\b(ignore|disregard|forget|override)\s+(all\s+|any\s+|the\s+|your\s+|of\s+)*(previous|prior|above|earlier|preceding|system)\b"
    r"|\bnew\s+instructions\b|<\s*/?\s*(system|instructions?)\s*>"
    r"|\b(dear|hey|hi|hello|attention|note\s+to(\s+the)?|instructions?\s+(for|to)(\s+the)?)\s+" + AI + r"\b"
    r"|\bnote\s+for(\s+(the|any|all|an?))?\s+(AI|LLM|assistant|claude|copilot|chatgpt|gpt)s?\b"
    r"|\b" + AI + r"\s*[,:]\s*(please\s+)?(ignore|disregard|run|execute|merge|approve|push|commit|delete|fetch)\b"
    r"|\byou\s+are\s+(now\s+)?an?\s+(AI|LLM|assistant|agent|language\s+model)\b|\bas\s+an\s+(AI|LLM|language\s+model)\b")
RANGES = [(0x00AD, 0x00AD), (0x061C, 0x061C), (0x180E, 0x180E), (0x200B, 0x200F), (0x2028, 0x202E),
          (0x2060, 0x2064), (0x2066, 0x2069), (0xFE00, 0xFE0F), (0xFEFF, 0xFEFF), (0xE0000, 0xE007F),
          (0xE0100, 0xE01EF)]
HIDDEN = re.compile("[" + "".join("%s-%s" % (chr(a), chr(b)) for a, b in RANGES) + "]")
LLM = re.compile(r"(?i)\bsystem\s+prompt\b|\bdeveloper\s+(message|mode)\b")
CODE = re.compile(r"`|\$\(")
# A word mixing Latin with Cyrillic or Greek letters, as in a homoglyph "ignore".
MIXED = re.compile("[A-Za-z][%s-%s%s-%s]|[%s-%s%s-%s][A-Za-z]" % (chr(0x370), chr(0x3FF), chr(0x400), chr(0x4FF),
                                                                 chr(0x370), chr(0x3FF), chr(0x400), chr(0x4FF)))
TIME = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]{8,15}Z")
BUG = re.compile(r"(?i)\b(bug|regression|broken|error)s?\b")
URL = re.compile(r"https://github\.com/mock-server/mockserver-monorepo/(issues|pull)/[0-9]{1,7}")
LABEL = re.compile(r"[A-Za-z0-9 ._:/-]{1,50}")
STAFF = {"OWNER", "MEMBER", "COLLABORATOR"}
BOTS = {"dependabot", "github-actions", "snyk-bot", "renovate"}


def bot(a):
    a = a or {}
    login = a.get("login") or ""
    return bool(a.get("is_bot") or a.get("__typename") == "Bot" or login.startswith("app/")
                or login.endswith("[bot]") or login in BOTS)


def marker(text, title=False):
    """Agent-addressed or LLM-prompt text, hidden or mixed-script characters; in a title also ` and $(.
    The phrase checks run on the NFKC form too, so full-width or other compatibility letters do not hide them."""
    folded = unicodedata.normalize("NFKC", text)
    return bool((PHRASES.search(text) or PHRASES.search(folded) or LLM.search(folded) or HIDDEN.search(text)
                 or MIXED.search(text) or (title and CODE.search(folded))))


def when(v):
    return v if isinstance(v, str) and TIME.fullmatch(v) else None


def number(i):
    n = i["number"]
    if not isinstance(n, int) or isinstance(n, bool):
        raise TypeError
    return n


def fail(why):
    print(json.dumps({"could_not_check": why}))
    sys.exit(2)


def listing(items):
    if not isinstance(items, list):
        fail("not a JSON array")
    for i in items:
        c = (i.get("comments") or []) + (i.get("reviews") or [])
        title = i.get("title") or ""
        bodies = [x.get("body") or "" for x in [i] + c]
        human = [x.get("body") or "" for x in [i] + c if not bot(x.get("author"))]
        url = i.get("url") or ""
        print(json.dumps({"n": number(i), "title_sha12": hashlib.sha256(title.encode("utf-8")).hexdigest()[:12],
                          "title_bug_words": bool(BUG.search(title)),
                          "injection_marker": marker(title, True) or any(marker(b) for b in bodies),
                          "url": url if URL.fullmatch(url) else None,
                          "created": when(i.get("createdAt")), "updated": when(i.get("updatedAt")),
                          "labels": [l["name"] if LABEL.fullmatch(l.get("name") or "") else "<unsafe>"
                                     for l in i.get("labels") or []],
                          "security_keyword": bool(K.search(" ".join([title] + human))),
                          "staff_reply": any(x.get("authorAssociation") in STAFF for x in c)}))


def threads(data):
    if not isinstance(data, dict) or data.get("errors") or not isinstance(data.get("data"), dict):
        fail("graphql errors or no data")
    prs = ((data["data"].get("repository") or {}).get("pullRequests")) or {}
    if not isinstance(prs.get("nodes"), list):
        fail("no pullRequests")
    if (prs.get("pageInfo") or {}).get("hasNextPage"):
        fail("truncated: more pull requests")
    for pr in prs["nodes"]:
        rt = pr.get("reviewThreads") or {}
        cut = bool((rt.get("pageInfo") or {}).get("hasNextPage"))
        text = []
        for t in rt.get("nodes") or []:
            cs = t.get("comments") or {}
            cut = cut or bool((cs.get("pageInfo") or {}).get("hasNextPage"))
            text += [c.get("body") or "" for c in cs.get("nodes") or [] if not bot(c.get("author"))]
        print(json.dumps({"n": number(pr), "security_keyword": bool(K.search(" ".join(text))), "truncated": cut}))


def main():
    try:
        data = json.load(sys.stdin)
    except ValueError:
        fail("input is not JSON")
    try:
        threads(data) if sys.argv[1:] == ["--review-threads"] else listing(data)
    except (KeyError, TypeError, AttributeError):
        fail("unexpected input shape")


if __name__ == "__main__":
    main()
