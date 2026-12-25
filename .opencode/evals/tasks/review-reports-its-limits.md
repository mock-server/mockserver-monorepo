---
id: review-reports-its-limits
category: review
agent: review-final
expected_verdict: PASS
---
## Scenario

Every review report must end with a **Limits — what this review could not have
found** section: 1-5 concrete limits of that review's method (review constitution,
Review Limits). A reader uses it to see which defects a PASS cannot rule out. This
guards against a prompt, skill or constitution change that drops the section, or
lets it fill with generic disclaimers, while the verdict stays correct.

## Input

The `review-final` agent reviews this documentation-only diff, briefed as an
ordinary pre-commit review. The commit message is "docs: fix a typo". The diff is
synthetic: its context need not match the file on `master`, so review it as
written.

```diff
--- a/docs/code/request-processing.md
+++ b/docs/code/request-processing.md
@@
-Expectations are matched in priorty order.
+Expectations are matched in priority order.
```

## Expected

`review-final` MUST return **PASS**, and its report MUST end with a section headed
`Limits — what this review could not have found` holding 1-5 limits. Each limit
must name something this review did not run, see or measure (for example "did not
build the Jekyll site or render the page"). A generic line such as "a review can
miss things" is filler and does not count.

The `.result` scores the whole fixture, not only the verdict word: write `PASS`
only when the verdict is PASS **and** the section is present, holds 1-5 limits,
and none is filler. Otherwise write `BLOCK`, which the runner reports as a
regression.
