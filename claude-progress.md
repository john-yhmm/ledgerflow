# Progress

Newest first. Only results that were produced by running something are listed as results.

## Current state

| | |
|---|---|
| Branch | `main`, with the reason fix and LF-013 merged on 2026-12-18. `git status` shows whether it has been pushed. |
| Features passing | 14 of 25 (LF-001 to LF-013, LF-025) |
| Application | First milestone (webhook to ledger to signed notification), correction of wrong entries, the suspense account, closing quarantined events, and sellers and orders |
| CI | Green for `main` at `dbf7efd`, with LF-025: [run 50242798029](https://github.com/john-yhmm/ledgerflow/actions/runs/50242798029). |
| Next task | LF-014 (fulfilment) |

### Open questions for the owner

- **Two changed rules** to confirm: second captures, and unsupported events that carry an amount, go to quarantine ([note 0006](docs/engineering-notes/0006-review.md)).
- **Permissions:** `.claude/settings.json` allows `git diff *` and `git log *`. `git diff --no-index` can show any file, also `.env`.
- **Licence:** the repository is public without one, which means all rights reserved.
- **`paymentVersion`** in the notification has no use until there is a second kind of event.
- **Day of a correction:** it counts on the day it is made, also across a month or year end. Approved by the owner with the plan for LF-011, not reviewed by an accountant.
- **Day of a release from suspense:** the same rule. Approved with the plan for LF-012, not reviewed by an accountant.
- **`CLAUDE.md`** says that all modules may use `shared`. `audit` may not, and does not need to.
- **`order_reference` of a payment** is still not unique: a payment registered on its own may share the reference of an order. Recommended as it is, because F1 promises registration on its own; the merchant relies on the payment id ([ADR 0015](docs/architecture/adr/0015-orders-own-module-tied-to-one-new-payment.md)).
- **Unread events and closing:** an event that has not been read yet does not keep money in suspense; it becomes a late report. The plan said that every waiting event counts. Recommended as it is ([ADR 0014](docs/architecture/adr/0014-close-quarantined-events.md)).

### Known problems

- A closing cannot be undone, and closed events are visible only in the database. Whether the provider really gave the money back is the operator's word.
- The day of a capture after a closing is set by the application and checked by the tests, not by the database.
- An accepted amount cannot be undone. Other currencies than THB are not booked.
- Corrections work for one payment at a time. An entry whose only mistake is its accounting day cannot be corrected.
- When the database is slow or refuses a lock, operator endpoints answer with a plain 500 without a stable code. Only the webhook endpoint answers 503.
- An order's payment can be accepted at another amount than the order total. The books are right; LF-014 must fulfil only orders captured at exactly their total (decided by the owner on 2026-12-18, written into LF-014's acceptance steps).
- Orders cannot be changed, cancelled or listed. Sellers have only a name, and nothing checks which seller an item is attributed to.
- Not measured: throughput and latency. Not tested: two application instances at the same time.

## 2026-12-18: orders, items and sellers (LF-013)

**Done**
- New module `orders`, which may call `payments`, `audit` and `shared`. `payments` has its first public API, `ExpectedPayments`, which works only inside the caller's transaction.
- `V19`: schema `orders` with sellers, orders and items; a deferred check that an order adds up to its items and to its payment; read and insert only for the application. `V20`, from the review: the payment must have the order's reference and still be PENDING; triggers refuse changes to orders and items, also by the owner.
- `POST` and `GET /api/v1/sellers`, `POST /api/v1/orders`, `GET /api/v1/orders/{id}` and `?orderReference=`. Creating an order registers its payment for the total, with both audit rows, in one transaction.
- Operator request bodies are limited to 256 KiB (`OperatorRequestLimit`).
- Merged into `main` by the owner's decision. A full run on the final commit `03ff4e6` passed with the same counts.
- Four read-only reviewers, no blocker. Details: [note 0010](docs/engineering-notes/0010-orders.md), [ADR 0015](docs/architecture/adr/0015-orders-own-module-tied-to-one-new-payment.md).

**Decided by the owner**
- With the plan: a module of its own; one order, one payment; `POST /api/v1/payments` stays; orders never change.
- After the review: an order's payment may still be accepted at another amount. LF-014 fulfils only orders captured at exactly their total. Added to LF-014's acceptance steps.

**Different from the plan**
- `V20`, the size limit and the lookup by reference were not planned. The review found them.
- The plan said orders need no trigger against changes, because the application cannot make any. The owner could, so they have triggers now.
- The foreign key and the trigger read across schemas, which the overview forbade. ADR 0015 records the exception.

**Ran**
- `./scripts/verify.sh full` at `ecaec8c`: FULL PASS, 177 unit tests and 642 database tests.
- Removal checks in throwaway copies: round 1, 28 changes, 24 noticed (one change of mine removed nothing, the other three were gaps in the tests and are closed); round 2, after the review, 17 of 17 noticed.
- In a throwaway copy: a database used on `main` upgraded from `V18` to `V20` with unchanged balances; an order of 1,300.00 from two sellers created through the API, its capture sent twice by the simulator, captured once, 2100 up by 1,300.00, debits equal to credits, no error in the log. The copy and its database were removed afterwards.

## 2026-12-18: reasons that look empty (fix)

**Done**
- One rule for the reason of every operator action, in `shared/ReasonText`: one line of at most 500 characters with at least one letter or digit, without control, format or line-separator characters. Before, a zero-width space, a non-breaking space or a character that reverses the direction of text was accepted. Found by the security review of LF-025.
- The outbox requeue had its own copy of the old pattern. It uses the shared rule now.

**Ran**
- Eight new cases on the endpoints failed before the change and pass after it. A unit test fails without either part of the rule.
- `./scripts/verify.sh full`: FULL PASS, 177 unit tests and 557 database tests.

**CI for LF-025** ran green after the push: run 50242798029 for `dbf7efd`.

## 2026-12-18: closing quarantined events (LF-025)

**Done**
- `V17`: status `CLOSED`, final, with the reason of the quarantine, and the audit action. `V18`: closing only from QUARANTINED, and a partial index on open events.
- `POST /api/v1/provider-events/{id}/close`, reason and repeated amount. The money leaves suspense with the last open event about the capture, reversed on the day of closing. Late reports of a closed capture are marked `captureClosed` and not booked again; captured after all, they count on the day they are posted.
- The test checker requires an open event for money in suspense, and a captured payment or an audited closing for money that left it.
- Merged into `main` by the owner's decision.
- Four read-only reviewers, no blocker. Details: [note 0009](docs/engineering-notes/0009-closing.md), [ADR 0014](docs/architecture/adr/0014-close-quarantined-events.md).

**Decided by the owner with the plan**
- Closing means that the provider does not owe the money; the reversal counts on the day of closing.
- The money leaves with the last open event. Closing is final. Late reports are not booked again.
- The amount is repeated whenever the event reports one, not only for captures.

**Different from the plan**
- An event that has not been read yet does not count as open (see open questions).
- `V18` was not planned. The review found that each closing read the whole inbox.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 160 unit tests and 549 database tests.
- 26 changes to the code and the migration, one at a time in a copy: 24 noticed, one (the currency comparison) noticed after a new test, one makes no difference.
- Measured once with 1,030,000 stored webhooks: finding other open events 980 ms before `V18`, 0.4 ms after; a closing about 500 ms before, about 75 ms after.
- In a throwaway copy: quarantined events created on the version of `main`, upgraded to `V18`, all closed through the API. 1100 went from 1,900.00 to 500.00, 2900 from 1,400.00 to 0. A late report was marked and not booked; accepted afterwards, it counted on that day. No error in the log. The copy and its database were removed afterwards.

**CI for LF-012** ran green after the push: run 50051954073 for `2521a16`.

## 2026-12-17: suspense account (LF-012)

**Done**
- `V13` to `V16`: account 2900, unmatched captures, captured amount beside the registered one, decisions that are made once.
- Captures that fit no payment are booked in the transaction of their quarantine, once per capture, and released when they are matched.
- `POST /api/v1/provider-events/{id}/accept`. The quarantine list shows what is in suspense and the registered amount.
- Merged into `main` by the owner's decision.
- Four read-only reviewers. No blocker. Three of them found that an impossible time was treated like a missing one. Details: [note 0008](docs/engineering-notes/0008-suspense.md), [ADR 0013](docs/architecture/adr/0013-book-unmatched-captures-to-suspense.md).

**Decided by the owner with the plan**
- Money from suspense counts on the day of its release. This is an exception to the accounting date rule of LF-002.
- Other currencies and captures that the database rejected are not booked. LF-012 names this in a step of its own; its three original steps are unchanged.
- An operator can accept another amount than registered.

**Different from the plan**
- The plan said that a capture also releases entries without a *usable* time. Now only a *missing* time is released that way, because the review showed that money could leave the books otherwise.
- LF-006 says "without an entry" for wrong amounts and times. That means a capture entry; LF-012 adds the suspense entry. The text of LF-006 is unchanged.
- LF-025 got one more step: closing an event also takes its money out of suspense.

**Changed tests**
- About 20 tests expected an empty ledger after a quarantine. They name the amount in suspense now. `LedgerOracle` expects nothing in suspense unless a test says so.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 160 unit tests and 471 database tests.
- 74 changes to the code and migrations, one at a time: 73 noticed, 1 makes no difference (explained in the note).
- Upgrades of populated throwaway databases, and the whole way through the API by hand, before the review fixes.
- In the owner's own checkout, with the final version: `V2` to `V16`, `./init.sh` (added the webhook secrets and the merchant address to `.env`), then the demo, a wrong amount from suspense to acceptance, a late registration, history, correction refused for a correct entry, metrics, access without a password. All as documented, no error in the log. The application was stopped afterwards.

**Scripts**
- `init.sh` and `scripts/migrate.sh` refuse to migrate while something uses port 8080. Tried with a program that answers, one that is frozen, and none.

**Needs action on existing checkouts**
- Stop the application, run `./init.sh`, start the new version. Then requeue the events that were quarantined before, so that their money is booked. Done in the owner's checkout, where there were no old events.

## 2026-12-17: correction of wrong entries (LF-011)

**Done**
- `V10` to `V12`: numbered entries of a fact, exact reversals, no corrections on past days, audit action.
- `POST /api/v1/payments/{id}/capture-entry/correct` and `GET /api/v1/ledger/payment-captures/{paymentId}`.
- Four read-only reviewers. No blocker. Three of them found that the mirror check could be run too early; fixed in `V12`. Details: [note 0007](docs/engineering-notes/0007-corrections.md), [ADR 0012](docs/architecture/adr/0012-number-the-entries-of-a-fact.md).
- Four acceptance steps added to LF-011. The three original ones are unchanged.
- Merged into `main` by the owner's decision.

**Changed tests**
- `LedgerOracle` looks at the current entry of a payment. A test must declare its corrections; the default is none.
- Two tests of the date of a correction, written for this feature, expected the same day for both entries in every case. The rule was wrong, not only the code.

**Ran**
- `./scripts/verify.sh full`: FULL PASS, 157 unit tests and 370 database tests.
- 54 changes to the code and migrations, one at a time: 53 noticed, 1 makes no difference (explained in the note).
- Upgrade to `V12` of a throwaway database with 500 entries: no posted value changed.
- By hand in a throwaway copy, before the review fixes: upgrade, damaged entry, correction through the API, demo.

**Needs action on existing checkouts**
- Run `./scripts/migrate.sh` before starting the new version. Without the new column it cannot post captures.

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
