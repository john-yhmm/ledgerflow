---
name: review-changes
description: Review the current LedgerFlow changes with the project's read-only review agents, verify their findings, and check docs, feature list and verification results. Use before finishing a feature or committing a risky change.
---

## Changes

- Files not committed: !`git status --short`
- Commits not on main: !`git log --oneline main..HEAD`

## Steps

1. Read the complete diff yourself, including the commits that are not on `main`.
2. Choose the agents that fit the change and start them in parallel. Give each the list of changed files and the intent, not your opinion of the code.

   | Change | Agent |
   |---|---|
   | Transactions, workers, modules, outbox | `architecture-reviewer` |
   | Ledger, amounts, payment states | `accounting-reviewer` |
   | Endpoints, signatures, roles, secrets, CI | `security-reviewer` |
   | New or changed tests, before `passes: true` | `test-reviewer` |

3. Check every finding against the code before believing it. Reproduce it with a failing test where possible. Reviewers are sometimes wrong, and a wrong fix costs more than a missed nit.
4. Fix confirmed blockers and majors, test first. List the rest with a reason.
5. Check that:
   - no committed migration changed
   - docs still match the code: schema, authorization matrix, threat model, capture sequence
   - no secret, payload or personal data is in the diff
   - nothing unused was added
   - `feature-list.json` claims only what a full run proved
6. Run `./scripts/verify.sh full`.

## Report

Findings with evidence and what was done about each, findings rejected and why, the result of the full run, and what remains.
