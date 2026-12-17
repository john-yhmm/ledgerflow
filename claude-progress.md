# Progress

Newest first. Only results that were produced by running something are listed as results.

## Current state

| | |
|---|---|
| Branch | `feat/payment-capture`, not pushed |
| Features passing | 6 of 24 (LF-001 to LF-006) |
| Application | Captures payments from webhooks, posts them and writes outbox events. Nothing sends the outbox events yet. |
| Next task | LF-007: outbox relay and signed notification. Then LF-008: process-kill test. |

## 2026-12-17: claim, process, quarantine, requeue (LF-005, LF-006)

**Done**
- `V5__create_outbox_event.sql`, `EventReader`, `EventProcessor`, `InboxWorker`, quarantine list with totals, requeue with reason and audit.
- The check after every database test now also compares payments, entries and outbox events with each other.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 121 unit tests and 212 database tests.
- 21 mechanisms removed one at a time: each was noticed. Table in `docs/engineering-notes/0004-claim-and-process.md`.

**Not run**
- `InboxSchedule`, which calls the worker in the background. Tests call the worker directly. The process-kill test will run it for real.

**Known problems**
- An operator cannot close a quarantined event, only requeue it. Repeated or hopeless events stay in the list.
- If a payment was registered with a wrong amount, its capture stays quarantined. LF-012 (suspense account) has to solve this.

## 2026-12-17: webhook verification and inbox (LF-004)

**Done**
- `V4__create_provider_event.sql`, `POST /webhooks/{provider}`, signature check, secrets per provider with rotation, `docs/architecture/webhook-contract.md`.
- Registration now refuses unknown providers. This closes the gap noted under LF-003.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 82 unit tests and 163 database tests.
- 12 protections removed one at a time: each was noticed. Table in `docs/engineering-notes/0003-webhook-intake.md`.

**Changed test**
- `another_broken_constraint_is_not_reported_as_a_duplicate` used a provider name that is too long. Such a name is now refused earlier, so the test uses an order reference that is too long. It checks the same rule.

**Needs action on existing checkouts**
- Run `./init.sh` again. It adds `LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS` to `.env`; without it the application does not start.

## 2026-12-17: payment, registration and state machine (LF-003)

**Done**
- `V3__create_payment_and_operator_action.sql`, `Payment` with its state machine, `POST /api/v1/payments`, `GET /api/v1/payments/{id}`, audit log, one shape for API errors, strict JSON.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 43 unit tests and 144 database tests.
- 15 rules removed one at a time. One removal was not noticed; a test was added and now catches it. Table in `docs/engineering-notes/0002-payment-state.md`.

## 2026-12-17: ledger posting (LF-002)

**Done**
- `V2__create_ledger.sql`: accounts, journal, balance trigger, immutability triggers, grants.
- `Ledger.postPaymentCapture`, trial balance endpoint, start-up check of journal privileges.
- `LedgerOracle`: checks the stored ledger after every database test with its own SQL. `TestRulesTest`: bans `@Transactional` in tests.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 20 unit tests and 98 database tests.
- All tests also with the machine's time zone set to UTC and to America/New_York.
- 16 protections removed one at a time: each was noticed by at least one test. Table in `docs/engineering-notes/0001-ledger-posting.md`.

**Not run**
- The new migration against the local database, and the endpoint by hand. Run `./scripts/migrate.sh` before starting the application, or it will refuse to start.

**Decided**
- No index on `journal_line.account_code`: the trial balance reads every line, so the index would not help.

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

- The migration hook in a live session: it refused an edit to `V1`.

**Not run**
- The CI workflow. Nothing has been pushed, so it has never executed.

## Open questions for the owner

- Licence. The repository is public without one, which means all rights reserved.

## Known problems

None yet.
