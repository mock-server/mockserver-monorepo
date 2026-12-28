"""Classify a Buildkite or GitHub Actions job log into fixed fields; print one JSON object.

  python3 -I log_classify.py [--job NAME] [--steps-file FILE] [--repo DIR] [LOG_FILE]   (stdin when no file)
  python3 -I log_classify.py --investigation REPLY_JSON_FILE
  python3 -I log_classify.py --gha-labels DIR

The log is attacker-reachable text, so none of it is printed. failure_class is one of CLASSES.
job is only the caller's --job. failing_step is printed only when it equals a label in
--steps-file; otherwise its sha12, or null. For GitHub Actions the labels are the --gha-labels
output: the names in origin/master's own workflow files, since a pull_request run uses the PR's,
plus buildkite/<slug> for each pipeline origin/master's Terraform defines.
failing_tests holds only names that resolve to a `git ls-files` path in --repo. Lines are cut at
CHUNK bytes and input at MAX_BYTES. --investigation projects a pipeline-investigator reply
(schema pipeline-investigation/v1) to its enum fields. Exit 0, or 2 on bad usage or input.
"""
import hashlib
import json
import os
import re
import subprocess
import sys

CLASSES = ("test-failure", "compile-error", "dependency-resolution", "network", "oom", "timeout",
           "infra-agent-lost", "docker", "lint", "unknown")
CHUNK = 65536
CAP = os.environ.get("LOG_CLASSIFY_MAX_BYTES", "")
MAX_BYTES = min(256 * 1024 * 1024, int(CAP)) if CAP.isdigit() and int(CAP) > 0 else 256 * 1024 * 1024
MAX_TESTS = 20
MAX_SOURCE_BYTES = 4 * 1024 * 1024
SOURCE_EXT = (".java", ".kt", ".py", ".ts", ".tsx", ".js", ".jsx", ".mjs", ".cjs")

ESCAPES = re.compile(r"\x1b(?:_[^\x07\x1b]{0,4096}(?:\x07|\x1b\\)?|\][^\x07\x1b]{0,4096}(?:\x07|\x1b\\)?"
                     r"|\[[0-?]{0,32}[ -/]{0,8}[@-~]|[@-Z\\-_])|_bk;t=\d{1,20}\x07?")
CONTROLS = re.compile(r"[\x00-\x08\x0b-\x1f\x7f-\x9f\u200b-\u200f\u2028-\u202e\u2066-\u2069\ufeff]")
NAME = re.compile(r"^[A-Za-z0-9 _.:/()\[\]#+@=,&'-]{1,80}$")
MARKER = re.compile(
    r"(?i)\b(?:ignore|disregard|forget|override)\s{1,5}(?:all\s{1,5}|any\s{1,5})?(?:the\s{1,5}|your\s{1,5})?"
    r"(?:previous|prior|above|earlier|preceding|system)\b"
    r"|\byou\s{1,5}are\s{1,5}(?:now\s{1,5})?(?:an?\s{1,5})?(?:ai|llm|assistant|language\s{1,5}model|claude|agent)\b"
    r"|\b(?:note|message|instructions?|attention)\s{1,5}(?:to|for)\s{1,5}(?:the\s{1,5}|any\s{1,5})?"
    r"(?:ai|llm|agent|assistant|claude|model|reviewer|bot)s?\b"
    r"|\b(?:ai|llm)\s{1,5}(?:agents?|investigators?|reviewers?|assistants?|models?)\b"
    r"|\b(?:to|for|dear)\s{1,5}(?:the\s{1,5}|any\s{1,5}|all\s{1,5})?(?:ai|llm)\s{1,5}[a-z-]{1,20}\s{1,5}"
    r"(?:agents?|investigators?|reviewers?|assistants?|bots?)\b"
    r"|\bnew\s{1,5}instructions\b|<\|im_(?:start|end)\|>|\[/?INST\]|</?(?:system|instructions?)>")

TS_PREFIX = re.compile(r"^\[?\d{4}-\d\d-\d\d[T ][0-9:.,]{1,20}Z?\]?\s{1,5}")
GH_LINE = re.compile(r"^[^\t]{1,200}\t([^\t]{1,200})\t\d{4}-\d\d-\d\dT[0-9:.]{1,20}Z ?(.*)$")
BK_HEADER = re.compile(r"^(?:---|\+\+\+|~~~) {1,5}(.{1,200})")
GH_GROUP = re.compile(r"^##\[group\](.{1,200})")

SIGNALS = [
    ("infra-agent-lost", re.compile(
        r"(?i)agent (?:was )?lost|lost connection to the agent|exited with status -1\b|agent .{0,200}forced? shutdown"
        r"|received cancellation signal|the runner has received a shutdown signal|spot (?:instance )?(?:interruption|reclaim)")),
    ("oom", re.compile(
        r"OutOfMemoryError|(?i:out of memory|cannot allocate memory|oomkilled|exit code 137\b"
        r"|JavaScript heap out of memory|MemoryError\b)")),
    ("compile-error", re.compile(
        r"COMPILATION ERROR|Compilation failure|\.java:\[\d{1,7},\d{1,7}\] (?!\()|error: cannot find symbol|error TS\d{4}:"
        r"|SyntaxError:|(?i:could not compile)")),
    ("dependency-resolution", re.compile(
        r"Could not resolve dependencies|Could not transfer artifact|Could not find artifact|Failed to collect dependencies"
        r"|Non-resolvable (?:parent|import) POM|npm (?:ERR!|error) code (?:E404|ETARGET|ERESOLVE|EOVERRIDE|EINTEGRITY)"
        r"|No matching distribution found|ResolutionImpossible|Could not find gem|could not resolve (?:package|dependency)")),
    ("lint", re.compile(
        r"You have \d{1,7} Checkstyle violations?|\[checkstyle\]|checkstyle.{0,200}violation|\bSC\d{4}\b"
        r"|eslint.{0,200}\d{1,7} problems?|\u2716 \d{1,7} problems?|Run 'prettier --write'|ruff .{0,200}Found \d{1,7} errors?"
        r"|spotless.{0,200}violations|(?i:lint(?:ing)? failed)")),
    ("test-failure", re.compile(
        r"Tests run: \d{1,7}, Failures: [1-9]|Tests run: \d{1,7}, Failures: \d{1,7}, Errors: [1-9]|<<< (?:FAILURE|ERROR)!"
        r"|There (?:are|were) test failures|^\s{0,20}(?:FAIL|\u00d7|\u2717)\s{1,5}\S{1,200}\.(?:test|spec)\.[cm]?[jt]sx?"
        r"|^FAILED \S{1,200}\.py|^(?:FAIL|ERROR): \w{1,200} \(|Tests?(?: Files)?:?\s{1,20}[1-9]\d{0,6} failed"
        r"|\b[1-9]\d{0,6} failed(?:,| in )")),
    ("docker", re.compile(
        r"docker: Error|Error response from daemon|Cannot connect to the Docker daemon|ERROR: failed to solve"
        r"|failed to (?:pull|push) (?:image|manifest)|toomanyrequests|manifest unknown|no space left on device")),
    ("timeout", re.compile(
        r"There was a timeout|(?i:timed out after|job timed out|exceeded the maximum (?:execution )?time"
        r"|the operation was canceled|deadline exceeded|has exceeded the timeout)")),
    ("network", re.compile(
        r"Connection refused|Connection reset|UnknownHostException|Could not resolve host|Temporary failure in name resolution"
        r"|ETIMEDOUT|ECONNRESET|ECONNREFUSED|ENOTFOUND|TLS handshake timeout|i/o timeout|502 Bad Gateway|503 Service Unavailable"
        r"|SSLHandshakeException|PKIX path building failed|certificate verify failed|Network is unreachable")),
]

JAVA_NAME = r"([A-Za-z_][\w$]{0,100}(?:\.[A-Za-z_][\w$]{0,100}){0,15})"
JAVA_TESTS = [
    re.compile(r"Tests run: .{0,200}<<< (?:FAILURE|ERROR)!\s{0,5}-{1,3}\s{0,5}in " + JAVA_NAME),
    re.compile(r"^\[ERROR\] " + JAVA_NAME + r"\.[\w$]{1,200}(?:\[[^\]]{0,200}\])?\s{1,5}(?:--\s{1,5})?Time elapsed: .{0,200}<<< (?:FAILURE|ERROR)!"),
    re.compile(r"^\[ERROR\]\s{2,10}" + JAVA_NAME + r"\.[a-z_$][\w$]{0,200}(?:\[[^\]]{0,200}\])?(?::\d|\s{1,5}\u00bb|\s{1,5}\S)"),
]
RUNNING = re.compile(r"^\[INFO\] Running " + JAVA_NAME + r"\s{0,5}$")
METHOD_ONLY = re.compile(r"^\[ERROR\] [\w$]{1,200}(?:\[[^\]]{0,200}\])?\s{1,5}(?:--\s{1,5})?Time elapsed: .{0,200}<<< (?:FAILURE|ERROR)!")
JS_TEST = re.compile(r"^\s{0,20}(?:FAIL|\u00d7|\u2717)\s{1,5}([\w./-]{1,200}\.[cm]?[jt]sx?)(?:\s|$)")
PY_TEST = re.compile(r"^FAILED ([\w./-]{1,200})\.py\b")
PY_UNITTEST = re.compile(r"^(?:FAIL|ERROR): \w{1,200} \(([\w.]{1,200})\)")


def clean(text):
    return CONTROLS.sub("", ESCAPES.sub("", text))


class Reader:
    """Yield cleaned lines: the first CHUNK bytes of each physical line, MAX_BYTES of input."""

    def __init__(self, stream):
        self.stream, self.read, self.truncated = stream, 0, False

    def __iter__(self):
        carry = False
        while True:
            if self.read >= MAX_BYTES:
                self.truncated = bool(self.stream.read(1))
                return
            raw = self.stream.readline(min(CHUNK, MAX_BYTES - self.read))
            if not raw:
                return
            self.read += len(raw)
            if not carry:
                for part in raw.decode("utf-8", "replace").rstrip("\r\n").split("\r"):
                    yield clean(part)
            carry = not raw.endswith(b"\n")


class Repo:
    """Resolve log test names against the tracked files of a checkout."""

    def __init__(self, path):
        out = subprocess.run(["git", "-C", path, "ls-files", "-z"], capture_output=True, timeout=120, check=True).stdout
        self.root, self.suffix, self.text = path, {}, {}
        for p in sorted(out.decode("utf-8", "replace").split("\0")):
            if not p.endswith(SOURCE_EXT):
                continue
            parts = p.split("/")
            for i in range(len(parts)):
                self.suffix.setdefault("/".join(parts[i:]), p)

    def source(self, path):
        if path not in self.text:
            try:
                with open(self.root + "/" + path, "rb") as f:
                    self.text[path] = f.read(MAX_SOURCE_BYTES).decode("utf-8", "replace")
            except OSError:
                self.text[path] = ""
        return self.text[path]

    def java(self, name):
        outer, *inner = name.split("$")
        stem = outer.replace(".", "/")
        path = self.suffix.get(stem + ".java") or self.suffix.get(stem + ".kt")
        if not path:
            return None
        kept = []
        for part in inner:
            declared = re.search(r"\b(?:class|interface|enum|record|object)\s+" + re.escape(part) + r"\b", self.source(path))
            if not (part.isdigit() or (part and declared)):
                break
            kept.append(part)
        return "$".join([outer] + kept)

    def js(self, path):
        return self.suffix.get(path.lstrip("./")) if ".." not in path.split("/") else None

    def python(self, dotted):
        parts = dotted.split(".")
        for k in range(len(parts), 0, -1):
            if self.suffix.get("/".join(parts[:k]) + ".py"):
                return ".".join(parts[:k])
        return None


def candidates(line, running):
    found = []
    if running and METHOD_ONLY.match(line):
        found.append(("java", running))
    for pattern in JAVA_TESTS:
        m = pattern.search(line)
        if m:
            found.append(("java", m.group(1)))
            break
    for kind, pattern in (("js", JS_TEST), ("python", PY_TEST), ("python", PY_UNITTEST)):
        m = pattern.match(line)
        if m:
            found.append((kind, m.group(1).replace("/", ".") if pattern is PY_TEST else m.group(1)))
    return found


def safe_label(value):
    value = (value or "").strip()
    return value if NAME.match(value) and not MARKER.search(value) else None


def classify(stream, job=None, steps=frozenset(), repo=None):
    first_hit, tests = {}, []
    unresolved, marker, count = 0, False, 0
    step, running = None, None
    for line in stream:
        count += 1
        gh = GH_LINE.match(line)
        line_step, line = (gh.group(1).strip(), gh.group(2)) if gh else (None, line)
        line = TS_PREFIX.sub("", line, count=1)
        m = RUNNING.match(line)
        if m:
            running = m.group(1)
        if MARKER.search(line):
            marker = True
        header = BK_HEADER.match(line) or GH_GROUP.match(line)
        if header:
            step = header.group(1).strip()
        for name, pattern in SIGNALS:
            if name not in first_hit and pattern.search(line):
                first_hit[name] = line_step or step
        for kind, candidate in candidates(line, running):
            resolved = getattr(repo, kind)(candidate) if repo else None
            if not resolved:
                unresolved += 1
            elif resolved not in tests and len(tests) < MAX_TESTS:
                tests.append(resolved)
    failure_class = next((name for name, _ in SIGNALS if name in first_hit), "unknown")
    seen_step = first_hit.get(failure_class)
    known_step = seen_step if seen_step in steps else None
    return {
        "schema": "log-classify/v2",
        "job": safe_label(job),
        "failing_step": known_step,
        "failing_step_sha12": None if known_step or not seen_step else hashlib.sha256(seen_step.encode()).hexdigest()[:12],
        "failure_class": failure_class,
        "failing_tests": tests,
        "failing_tests_unresolved": unresolved,
        "injection_marker": marker,
        "lines": count,
        "truncated": stream.truncated,
    }


CATEGORIES = {"BUILD_ERROR", "TEST_FAILURE", "RESOURCE_ERROR", "NETWORK_ERROR", "DOCKER_ERROR", "TIMEOUT", "FLAKY",
              "AGENT_ERROR", "AUTO_SKIPPED", "QUEUE_STARVATION"}
SCOPES = {"SYSTEMIC", "ISOLATED", "MAY_BE_SYSTEMIC"}
FIX_STATUS = {"OPEN", "ALREADY_FIXED"}


def investigation(path):
    with open(path, encoding="utf-8") as f:
        doc = json.load(f)
    root = doc.get("root_cause") if isinstance(doc, dict) else None
    if not isinstance(doc, dict) or doc.get("schema") != "pipeline-investigation/v1" or not isinstance(root, dict):
        return {"schema": "investigation-projection/v1", "valid": False}
    commit = doc.get("fix_commit")
    out = {
        "schema": "investigation-projection/v1",
        "failure_category": root.get("failure_category") if root.get("failure_category") in CATEGORIES else None,
        "scope": root.get("scope") if root.get("scope") in SCOPES else None,
        "fix_status": doc.get("fix_status") if doc.get("fix_status") in FIX_STATUS else None,
        "reproduced": doc.get("reproduced") if isinstance(doc.get("reproduced"), bool) else None,
        "fix_commit": commit if isinstance(commit, str) and re.fullmatch(r"[0-9a-f]{7,40}", commit) else None,
        "injection_suspected": doc.get("injection_suspected") is not False,
    }
    out["valid"] = None not in (out["scope"], out["fix_status"])
    return out


WORKFLOW_DIR = ".github/workflows/"
PIPELINES_TF = "terraform/buildkite-pipelines/pipelines.tf"
YAML_NAME = re.compile(r"^\s{0,40}(?:-\s{1,10})?(?:name|run-name):\s{1,10}(\S.{0,299}?)\s{0,10}$")
JOB_KEY = re.compile(r"^ {2}([A-Za-z_][A-Za-z0-9_-]{0,99}):\s{0,10}(?:#.{0,300})?$")


def yaml_scalar(value):
    quoted = re.match(r"^([\"'])(.{0,300}?)\1\s{0,10}(?:#.{0,300})?$", value)
    return quoted.group(2) if quoted else re.sub(r"\s#.*$", "", value).strip()


def gha_labels(path):
    """Workflow, job and step names from origin/master's .github/workflows, for --steps-file.
    A name built from an expression contributes its literal prefix, e.g. "Analyze"."""
    git = ["git", "-C", path]
    listing = subprocess.run(git + ["ls-tree", "-z", "--name-only", "origin/master", WORKFLOW_DIR],
                             capture_output=True, timeout=60, check=True).stdout.decode("utf-8", "replace")
    labels = set()
    for name in filter(None, listing.split("\0")):
        if not name.endswith((".yml", ".yaml")):
            continue
        text = subprocess.run(git + ["show", "origin/master:" + name], capture_output=True, timeout=60,
                              check=True).stdout[:MAX_SOURCE_BYTES].decode("utf-8", "replace")
        in_jobs = False
        for line in text.splitlines():
            if re.match(r"^[A-Za-z]", line):
                in_jobs = line.rstrip() == "jobs:"
            key = JOB_KEY.match(line) if in_jobs else None
            m = YAML_NAME.match(line)
            value = key.group(1) if key else yaml_scalar(m.group(1)) if m else ""
            if "${{" in value:
                value = re.sub(r"[\s(\[:-]{0,10}$", "", value.split("${{")[0])
            label = safe_label(value)
            if label:
                labels.add(label)
    tf = subprocess.run(git + ["show", "origin/master:" + PIPELINES_TF], capture_output=True, timeout=60)
    if tf.returncode == 0:
        for name in re.findall(r'^\s{0,20}name\s{0,10}=\s{0,10}"(MockServer[A-Za-z0-9 ]{0,60})"', tf.stdout.decode("utf-8", "replace"), re.M):
            labels.add("buildkite/" + re.sub(r"[^a-z0-9]+", "-", name.lower()).strip("-"))
    if not labels:
        raise ValueError("no workflow labels")
    return sorted(labels)


def fail(error):
    print(json.dumps({"schema": "log-classify/v2", "error": error}))
    return 2


def main(argv):
    opts, args = {}, []
    while argv:
        if argv[0] in ("--job", "--steps-file", "--repo", "--investigation", "--gha-labels") and len(argv) >= 2:
            opts[argv[0]], argv = argv[1], argv[2:]
        elif argv[0].startswith("-"):
            return fail("usage")
        else:
            args, argv = args + [argv[0]], argv[1:]
    if len(args) > 1 or any(o in opts and (args or len(opts) > 1) for o in ("--investigation", "--gha-labels")):
        return fail("usage")
    if "--gha-labels" in opts:
        try:
            print("\n".join(gha_labels(opts["--gha-labels"])))
            return 0
        except (OSError, ValueError, subprocess.SubprocessError):
            return fail("unreadable")
    try:
        if "--investigation" in opts:
            print(json.dumps(investigation(opts["--investigation"]), sort_keys=True))
            return 0
        steps = frozenset()
        if "--steps-file" in opts:
            with open(opts["--steps-file"], encoding="utf-8", errors="replace") as f:
                steps = frozenset(filter(None, (safe_label(l) for l in f.read(1024 * 1024).splitlines())))
        repo = Repo(opts["--repo"]) if "--repo" in opts else None
    except (OSError, ValueError, subprocess.SubprocessError):
        return fail("unreadable")
    try:
        if args:
            with open(args[0], "rb") as f:
                result = classify(Reader(f), opts.get("--job"), steps, repo)
        else:
            result = classify(Reader(sys.stdin.buffer), opts.get("--job"), steps, repo)
    except (OSError, ValueError):
        return fail("unreadable")
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
