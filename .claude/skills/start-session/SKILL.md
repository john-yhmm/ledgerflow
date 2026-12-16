---
name: start-session
description: Load the state of LedgerFlow at the start of a session, check that the repository is healthy, and propose the next task. Use at the start of work or after a long break.
allowed-tools: Read, Glob, Grep, Bash(git status *), Bash(git log *), Bash(./scripts/verify.sh quick)
---

## State now

- Branch and changes: !`git status --short --branch`
- Last commits: !`git log --oneline -8`

## Steps

1. Read `claude-progress.md`, then `feature-list.json`.
2. If there are uncommitted changes, say what they are. They belong to the owner: do not discard or commit them without asking.
3. Run `./scripts/verify.sh quick`. If it fails, report it and make fixing it the next task.
4. Compare the progress file with the commits. Say where they disagree.
5. Pick the next task: the highest-priority feature with `passes: false` whose dependencies all pass.

## Report

In at most ten lines: where the project stands, whether the quick check passed (and that it is partial), open problems, and the proposed next task with its reason. Then stop and wait for the owner.
