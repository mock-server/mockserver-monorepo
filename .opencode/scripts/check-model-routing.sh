#!/usr/bin/env bash
# Model-routing check (spec §5.6, C6). See .opencode/rules/subagent-routing.md
#
# Usage: check-model-routing.sh [agent...]   (default: every .opencode/agents/<name>.md)
#
# Asks opencode which model each agent resolves to (`opencode debug agent <name>`) and
# prints "<agent> <provider/model>", or "<agent> unrouted" when nothing pins one, so the
# agent would silently run on the session's model. When OPENCODE_CONFIG pins an agent's
# model, the resolved model must equal it, else "<agent> mismatch ...".
#
# Exit 0 = every agent routed. 1 = an agent is unrouted or mismatched.
# 2 = the check could not run (opencode missing, a failed call, unreadable output).
set -uo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ -n "${OPENCODE_CONFIG:-}" && "$OPENCODE_CONFIG" != /* ]]; then
  export OPENCODE_CONFIG="$PWD/$OPENCODE_CONFIG"
fi
cd "$repo_root" || exit 2

python3 -I - "$repo_root" "${OPENCODE_BIN:-opencode}" "$@" <<'PY'
import json, os, shutil, subprocess, sys

repo_root, opencode_bin, names = sys.argv[1], sys.argv[2], sys.argv[3:]
sys.path.insert(0, os.path.join(repo_root, "scripts", "security"))
from agent_config_scan import strip_jsonc

if shutil.which(opencode_bin) is None:
    print("ERROR: %s not found; cannot check model routing" % opencode_bin)
    sys.exit(2)
if not names:
    names = sorted(f[:-3] for f in os.listdir(os.path.join(repo_root, ".opencode", "agents")) if f.endswith(".md"))

intended = {}
profile = os.environ.get("OPENCODE_CONFIG")
if profile:
    try:
        with open(profile, encoding="utf-8") as handle:
            agents = json.loads(strip_jsonc(handle.read())).get("agent", {})
        intended = {n: a.get("model") for n, a in agents.items() if isinstance(a, dict)}
    except (OSError, ValueError, AttributeError) as error:
        print("ERROR: cannot read OPENCODE_CONFIG %s: %s" % (profile, error))
        sys.exit(2)


def model_id(model):
    if isinstance(model, dict) and model.get("providerID") and model.get("modelID"):
        return "%s/%s" % (model["providerID"], model["modelID"])
    return model if isinstance(model, str) and model else None


status = 0
for name in names:
    proc = subprocess.run([opencode_bin, "debug", "agent", name], stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, universal_newlines=True)
    try:
        resolved = json.loads(proc.stdout) if proc.returncode == 0 else None
    except ValueError:
        resolved = None
    if not isinstance(resolved, dict) or resolved.get("name") != name:
        print("ERROR: opencode debug agent %s failed: %s" % (name, (proc.stderr or proc.stdout).strip()[:300]))
        sys.exit(2)
    model = model_id(resolved.get("model"))
    if model is None:
        print("%s unrouted" % name)
        status = 1
    elif intended.get(name) is not None and intended[name] != model:
        print("%s mismatch resolved=%s intended=%s" % (name, model, intended.get(name)))
        status = 1
    else:
        print("%s %s" % (name, model))
sys.exit(status)
PY
