# Progress

Newest first. Only results that were produced by running something are listed as results.

## Current state

| | |
|---|---|
| Branch | `main`, pushed to GitHub on 2026-12-17 |
| Features passing | 10 of 25 (LF-001 to LF-010): the first milestone |
| Application | Complete for the first milestone: webhook to ledger to signed notification |
| CI | Green: first run, 2026-12-17, commit `8398ea5`, [run 49968665629](https://github.com/john-yhmm/ledgerflow/actions/runs/49968665629) |
| Next task | LF-011 (reversals), then LF-012 (suspense account) |

### Open questions for the owner

- **Two changed rules** to confirm: second captures, and unsupported events that carry an amount, go to quarantine ([note 0006](docs/engineering-notes/0006-review.md)).
- **Permissions:** `.claude/settings.json` allows `git diff *` and `git log *`. `git diff --no-index` can show any file, also `.env`.
- **Licence:** the repository is public without one, which means all rights reserved.
- **`paymentVersion`** in the notification has no use until there is a second kind of event.
- **`CLAUDE.md`** says that all modules may use `shared`. `audit` may not, and does not need to.

### Known problems

- Quarantined money is not in the ledger (LF-012), and a quarantined event cannot be closed (LF-025).
- A wrong ledger entry cannot be corrected yet (LF-011).
- Not measured: throughput and latency. Not tested: two application instances at the same time.

## 2026-12-17: false alarms from GitHub's secret scanning

- GitHub reported six "Stripe Webhook Signing Secrets". All were test values or the published example key of the Standard Webhooks scheme, which uses the same prefix. **No real secret was exposed, and nothing had to be replaced.**
- The six alerts are closed as "used in tests", with a reason on each.
- Test secrets are now built from readable text, so no file contains a value that looks like a key. They remain in the git history, which was not rewritten.
- `./scripts/verify.sh full`: FULL PASS, 149 unit tests and 279 database tests.

## 2026-12-17: merged and pushed

- `feat/payment-capture` merged into `main` by the owner's decision. The owner pushed it.
- CI ran for the first time, on Ubuntu: FULL PASS with the same numbers as locally, 145 unit tests and 279 database tests, none skipped. The older notes below that say CI has never run were true when they were written.

## 2026-12-17: independent review and its fixes

**Done**
- Four read-only reviewers. Their findings, what was changed and what was not: `docs/engineering-notes/0006-review.md`.
- `V7` to `V9`: capture time, limits for journal dates, no read access to the audit log.
- **Changed rule:** a second capture of a payment at another time is quarantined and no longer ignored.
- **Changed rule:** an event of an unsupported type is quarantined if it carries an amount.
- `feature-list.json` names the proof of each acceptance step. LF-025 (closing a quarantined event) is new.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 145 unit tests and 279 database tests.
- 39 changes to the code, one at a time: 38 noticed, 1 cannot be noticed (explained in the note).
- Upgrade in a throwaway copy: previous commit with a captured payment, then `V7` to `V9`, then the demo again.
- Search of the whole git history for secrets: none.

**Open for the owner**
- `.claude/settings.json` allows `git diff *` and `git log *` without asking. `git diff --no-index` can show any file, also `.env`. The security reviewer suggests allowing only exact commands. Not changed, because permissions are the owner's decision.
- `CLAUDE.md` says that all modules may use `shared`. In the code, `audit` may not and does not need to.
- `paymentVersion` in the notification has no use until there is a second kind of event.
- `./init.sh` has to run once in the existing checkout: it adds the webhook secrets and runs `V2` to `V9`.

## 2026-12-17: relay, crash tests, metrics, simulator (LF-007 to LF-010)

**Done**
- `V6__index_dead_outbox_events.sql`, relay with signed notifications, list and requeue of dead events, metrics, traceable JSON logs.
- `CrashRecoveryIT` kills the packaged application inside the processing transaction, and after the merchant received a notification.
- `simulator/ProviderSimulator.java`, `scripts/simulator.sh`, `scripts/api.sh`, `scripts/demo.sh`, runbook, interview guide.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 131 unit tests and 237 database tests.
- In a throwaway copy with its own database and `.env`: `./init.sh` from nothing, `./scripts/demo.sh` three times, and the manual crash steps from `docs/operations/local-development.md`. All as documented.
- 14 mechanisms removed one at a time: each was noticed. Table in `docs/engineering-notes/0005-delivery-and-crashes.md`.

**Not run**
- The scripts against the owner's own `.env` and database.
- The CI workflow. Nothing has been pushed.
- More than one application instance at the same time.

## 2026-12-17: claim, process, quarantine, requeue (LF-005, LF-006)

**Done**
- `V5__create_outbox_event.sql`, `EventReader`, `EventProcessor`, `InboxWorker`, quarantine list with totals, requeue with reason and audit.
- The check after every database test now also compares payments, entries and outbox events with each other.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 121 unit tests and 212 database tests.
- 21 mechanisms removed one at a time: each was noticed. Table in `docs/engineering-notes/0004-claim-and-process.md`.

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
