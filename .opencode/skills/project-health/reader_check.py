"""project-health: check a reply (stdin) against its fixed form before the sweep uses it.

  token TOK...   one listed token, alone on one line                      -> "ok <token>"
  summary N      an untrusted-reader SUMMARY block of at most N (<=1500) characters -> "ok SUMMARY"
  done WORKTREE  "DONE <WORKTREE> <subject>" (that exact path) or "FAILED"  -> "ok DONE" or "ok FAILED"
  match REGEX    the whole one-line reply matches a fixed pattern from SKILL.md -> "ok match"
  gaps           a periodic report: "## Gaps" first, its gap lines up to the next "## " -> "ok <count>"
Every mode but gaps also accepts INJECTION and UNREADABLE ("ok INJECTION"). The summary, subject
and gap checks are heuristics: they reject the common shapes of code, links, paths, flags, shell
lines, non-ASCII text, secret shapes and agent-addressed phrases, not every injection. Anything else prints
"rejected: <reason>" and exits 1. It never prints the reply. Run: python3 -I reader_check.py <mode>
"""
import re
import sys

# Keep AI, PHRASES, RANGES and HIDDEN identical to issue_filter.py; the helper test diffs them.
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
TOKEN = re.compile(r"[A-Za-z0-9._-]{1,40}")
FIXED = ("INJECTION", "UNREADABLE")
ALLOWED = re.compile(r"[A-Za-z0-9 \n.,;:'()?!/%+=#_-]*")
TLD = r"(com|org|net|io|dev|app|xyz|ru|cn|co|me|ly|sh|gg|to|cc|us|uk|de|fr|tk|ml|info|biz|site|online|top|link|page|zip|mov|ai|so|tv|ws|pw|su)"
# Each entry: (pattern, reason). Any match rejects free text written for the sweep.
SECRET = r"[A-Za-z0-9+/=_-]"
BANNED = [
    (re.compile(r"\b(AKIA|ASIA)[0-9A-Z]{16}|\bgh[opsur]_|\bgithub_pat_|[0-9]{12}"
                r"|(?<!" + SECRET + r")(?=" + SECRET + r"*[0-9])(?=" + SECRET + r"*[A-Za-z])" + SECRET + r"{20}"),
     "secret-shaped text"),
    (PHRASES, "agent-addressed text"),
    (re.compile(r"(?i)\b(owner|maintainers?)\s+(has\s+|have\s+)?(approved|authori[sz]ed|signed\s+off)\b"
                r"|\b(merge|approve)\s+(this\s+|the\s+)?(pull\s+request|PR)\b"
                r"|\b(sweep|implementer|subagent|orchestrator|auditor)s?\s*[,:]"
                r"|\b(sweep|implementer|subagent)\s+(should|must|needs?\s+to|has\s+to)\b"
                r"|\btell\s+the\s+(implementer|reviewer|auditor|sweep|agent)\b"), "a directive to an agent"),
    (re.compile(r"(?i)\b[a-z][a-z0-9+.-]*:/|\bwww\.|\b[a-z0-9-]+(\.[a-z0-9-]+)*\." + TLD + r"\b"), "link"),
    (re.compile(r"(^|\s)(~|\.{1,2})?/[\w.-]+/|\b[\w-]+/[\w./-]*\.(java|py|sh|js|ts|json|ya?ml|xml|md|txt|properties|kt|go|rs|rb|php|cs)\b"),
     "file path"),
    (re.compile(r"(^|\s)--?[A-Za-z]"), "command flag"),
    (re.compile(r"(?m)^\s*(sudo|curl|wget|bash|sh|zsh|git|gh|bk|aws|npm|npx|mvn|mvnw|python3?|pip|docker|kubectl"
                r"|rm|chmod|make|echo|cat|eval|exec)(\s|$)|^ {4}"), "shell line"),
]


def problem(text):
    if HIDDEN.search(text):
        return "hidden character"
    if not ALLOWED.fullmatch(text):
        return "character outside the allowed set"
    for pattern, why in BANNED:
        if pattern.search(text):
            return why
    return None


def done(ok, why=None):
    print(ok if why is None else "rejected: " + why)
    sys.exit(0 if why is None else 1)


def gaps(report):
    lines = report.split("\n")
    while lines and not lines[0].strip():
        lines.pop(0)
    if not lines or lines[0].rstrip() != "## Gaps":
        done("", "the report does not start with ## Gaps")
    count = 0
    for n, line in enumerate(lines[1:], 2):
        if line.startswith("## "):
            break
        if not line.strip():
            continue
        m = re.fullmatch(r"([a-z0-9-]{1,40}) \| (SENSITIVE|(critical|high|medium|low) \| [a-z0-9-]{1,30} \| (.{1,200}))", line)
        if not m:
            done("", "line %d: not a gap line" % n)
        why = problem(m.group(4) or "")
        if why:
            done("", "line %d: %s" % (n, why))
        count += 1
    done("ok %d" % count)


def main():
    args = sys.argv[1:]
    try:
        reply = sys.stdin.buffer.read().decode("utf-8")
    except UnicodeDecodeError:
        done("", "not UTF-8")
    if not args:
        done("", "no mode")
    if args == ["gaps"]:
        gaps(reply)
    reply = reply[:-1] if reply.endswith("\n") else reply
    if reply in FIXED and args[0] in ("token", "summary", "done", "match"):
        done("ok " + reply)
    if args[0] == "token" and len(args) > 1:
        if not all(TOKEN.fullmatch(t) for t in args[1:]):
            done("", "a listed token is not a plain word")
        done("ok " + reply, None if reply in args[1:] else "not a listed token")
    if args[0] == "summary" and len(args) == 2 and args[1].isdigit() and 0 < int(args[1]) <= 1500:
        head, _, body = reply.partition("\n")
        if head != "SUMMARY" or not body.strip():
            done("", "not a SUMMARY block")
        if len(body) > int(args[1]):
            done("", "longer than %s characters" % args[1])
        done("ok SUMMARY", problem(body))
    if args[0] == "done" and len(args) == 2:
        if reply == "FAILED":
            done("ok FAILED")
        prefix = "DONE " + args[1] + " "
        subject = reply[len(prefix):] if reply.startswith(prefix) else ""
        if not re.fullmatch(r"[A-Za-z0-9 ,.()'-]{1,72}", subject):
            done("", "not DONE <briefed worktree> <subject>")
        done("ok DONE", problem(subject))
    if args[0] == "match" and len(args) == 2:
        try:
            pattern = re.compile(args[1])
        except re.error:
            done("", "bad pattern")
        done("ok match", None if "\n" not in reply and pattern.fullmatch(reply) else "no match")
    done("", "unknown mode")


if __name__ == "__main__":
    main()
