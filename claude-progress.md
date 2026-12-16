# Progress

Newest first. Only results that were produced by running something are listed as results.

## Current state

| | |
|---|---|
| Branch | `main` |
| Features passing | 1 of 24 (LF-001) |
| Application | Starts, refuses everything except health and metrics. No business features. |
| Next task | LF-002: ledger tables and posting |

## 2026-12-17: project set-up

**Done**
- Ignore rules, README, product, domain, accounting, architecture, database, security and testing docs, 11 ADRs.
- `CLAUDE.md`, 5 path-scoped rules, 4 read-only review agents, 4 skills, project permissions, 1 hook.
- `feature-list.json` with 10 features for the first milestone and 14 later ones.
- Backend skeleton, database roles and limits, first migration, `init.sh`, `scripts/`, CI workflow, Dependabot.

**Ran**
- The migration hook against a throwaway repository: 6 of 6 cases as expected (committed, deleted, uncommitted, new, unrelated file, unreadable input).

- `./init.sh` twice: healthy both times, `.env` unchanged by the second run.
- `./scripts/verify.sh full`: FULL PASS, 9 unit tests and 19 database tests.
- `verify.sh` refused, as it should: an edited, a committed-edited and a renamed migration; missing Docker; JDK 23; features claimed without tests, with a test that did not run, with a skipped test, or with a dependency that does not pass.
- Protections removed to see the tests fail: the 15-second limit, the revoked database privileges, the module boundary.

**Not run**
- The CI workflow. Nothing has been pushed, so it has never executed.
- The migration hook inside a live Claude Code session. Only the script itself was tested.

## Open questions for the owner

- Licence. The repository is public without one, which means all rights reserved.

## Known problems

None yet.
