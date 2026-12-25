---
description: Critical review of a specification or design document
---
Use the Agent tool to spawn a `review-final` subagent to perform a deep, read-only specification review for the following request:

$ARGUMENTS

The review-final agent will:
1. Read `.opencode/rules/review-constitution.md` and apply all 8 lenses
2. Build an independent model of the problem and scope
3. Check clarity, testability, edge cases, constraints, and rollout risk
4. Format findings using constitution finding format with principle IDs (e.g., [AMB-04], [INC-11])
5. Complete the Review Completeness Check
6. Return PASS or BLOCK with severity-ranked findings and actionable fixes
7. Cite concrete sections or file references for each finding
8. End with the constitution's `Limits — what this review could not have found` section (1-5 concrete limits; a limit hiding a likely defect is a finding instead)
