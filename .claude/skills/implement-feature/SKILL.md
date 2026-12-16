---
name: implement-feature
description: Implement one feature from feature-list.json as a complete, tested slice, with design, tests first, proof that protections matter, review and updated docs. Use when asked to build or continue a LedgerFlow feature.
argument-hint: "[feature id, e.g. LF-004]"
---

Feature: $ARGUMENTS. If no id was given, propose the next one and ask.

## 1. Design, before any code

Read the feature in `feature-list.json` and stop if a dependency does not pass. Read the docs and rules it touches. Then write, briefly:

- the business problem and the engineering problem
- the chosen design and at least two alternatives, with the reason each was rejected
- what happens if the process dies between any two commits
- the tests that will prove it

Ask the owner only about decisions that are theirs: money rules, scope, anything hard to undo. An ADR is needed when the choice would be expensive to reverse.

## 2. Build

1. Write the tests. Run them. See them fail for the expected reason.
2. Write the smallest code that passes.
3. For each lock, constraint or check: remove it, see a test fail, restore it. Keep the output.
4. Commit in small steps with a clear purpose.
5. After a core piece of logic, stop and explain it: what it does, why this way, what was rejected, how it fails, which tests prove it.

Never weaken a test. Never leave a half-built path reachable without saying so.

## 3. Finish

1. Run `./scripts/verify.sh full` and read the output.
2. Run `/review-changes`.
3. Write an engineering note in `docs/engineering-notes/` for a substantial feature: problem, design, alternatives, evidence, limits, how to explain it in an interview.
4. List the tests in `feature-list.json` and set `passes` to true only after they ran in a full run.
5. Update the docs the change made wrong, then `claude-progress.md`.
