# LedgerFlow

Educational, backend-first simulation of marketplace payments: signed provider webhooks, a payment state machine, a double-entry ledger and an outbox. The question it studies is how to stay correct when events are duplicated, delayed, reordered or ambiguous, and when processes crash.

It is a simulation. Synthetic data only: no real money, cards, customers or provider accounts.

## Start of a session

1. Read `claude-progress.md` and `feature-list.json`, then `git status` and `git log --oneline -10`.
2. Run `./scripts/verify.sh quick` before changing anything. If it fails, fix that first.
3. Work on one feature at a time.

## Commands

| Command | What it does |
|---|---|
| `./init.sh` | Checks tools, adds missing values to `.env`, starts PostgreSQL, migrates, smoke-tests the app. Also after an update. The app must be stopped. |
| `./scripts/run-app.sh` | Runs the app on http://127.0.0.1:8080 |
| `./scripts/migrate.sh` | Runs new migrations as the owner role. The app must be stopped. |
| `./scripts/demo.sh` | Plays a difficult payment against the running app and checks the result |
| `./scripts/verify.sh quick` | Format, compile, unit tests, module rules. No Docker. **Partial: never proof that a feature works.** |
| `./scripts/verify.sh full` | Everything, on real PostgreSQL. Required before a feature counts as done. |
| `cd backend && ./mvnw spotless:apply` | Formats the code |
| `cd backend && ./mvnw verify -Dit.test=LedgerPostingIT` | Runs one database test class |

Always use `backend/mvnw`, never a global `mvn`: the build needs JDK 25.

## Layout

```
backend/src/main/java/io/ledgerflow/
  orders/     sellers, orders and their items; creating an order registers its payment
  payments/   payment, state machine, webhook endpoint, inbox and its worker, unmatched captures
  ledger/     accounts, posting rules, journal, corrections, suspense, trial balance
  messaging/  outbox, relay, signed notifications
  audit/      operator actions
  shared/     value types that two modules need
backend/db/bootstrap/   database roles (superuser, once)
backend/db/migration/   Flyway migrations (run as owner, never by the app)
simulator/              fake provider and merchant; shares no code with the backend
docs/                   see "Where to look"
```

Allowed calls: `orders` to `payments`, `audit`; `payments` to `ledger`, `messaging`, `audit`; `messaging` to `audit`; all to `shared`. Nothing else. `ModuleStructureTest` checks Java types but cannot see SQL strings. The one SQL read across schemas is `orders` reading `payments.payment` (ADR 0015).

## Rules that are never broken

**Money and ledger**
- Amounts are `long` satang (minor units). Never `double` or `float`.
- A posted journal row is never updated or deleted. Correct it with a reversal.
- Payment change, journal entry and outbox row commit in one transaction.
- Never disable a ledger trigger or grant the app role more than it needs.
- Never retry an uncertain payout without checking the provider first. (Payouts do not exist yet.)

**Database**
- A committed migration never changes. Add a new one.
- No network call inside a database transaction.

**Security**
- Verify a webhook's signature over the raw bytes before parsing or storing anything.
- No secrets, payloads or signatures in logs, commits or error responses. Never read `.env`.
- Any AI feature gets read-only, narrow access. It never approves payouts, issues refunds or changes the ledger.

**Honesty**
- Say "at least once" and "idempotent". Never claim exactly-once delivery or processing.
- Never state a benchmark, test result or compliance claim that was not produced here. Use the labels Implemented, Tested, Partially implemented, Assumed, Not yet verified, Known limitation.
- Never weaken a test to make code pass. If the test is wrong, explain why before changing it.

**Git**
- Never push without the owner's approval; the GitHub repository is public.
- Never rewrite history or discard uncommitted work.

## Conventions

- Java 25, Spring Boot 4.2, package `io.ledgerflow`, palantir-java-format through Spotless.
- Package-private by default. Public types in a module's top package are its API.
- Constructor injection, records for values, no Lombok.
- `JdbcClient` with explicit SQL everywhere except `Payment`, which uses JPA.
- Test names say what must hold: `second_capture_posting_for_a_payment_is_rejected`.
- `*Test` runs without Docker. `*IT` uses PostgreSQL through Testcontainers and is never `@Transactional`.
- Comments explain why. Do not restate the code.
- Commits: small, `type: summary`, one purpose.

Path-specific rules load from `.claude/rules/`.

## Working on a feature

1. State the business problem, the engineering problem, at least two alternatives and the choice.
2. Write the failing test first.
3. Implement the smallest complete slice.
4. Prove that a protection matters: remove it, see the test fail, restore it.
5. Run `./scripts/verify.sh full` and read the output.
6. Use the review agents for changes to money, security or transactions.

**How to work with the owner:** Claude implements, then stops after each core piece of logic and explains what it does, why this way, what was rejected and how it fails. Explain; do not quiz, unless the owner runs `/explain-and-defend`.

## End of a session

1. `./scripts/verify.sh full`, or say plainly that it was not run and why.
2. Read `git diff`. Remove unused code. Look for security and reliability problems.
3. Update the docs that the change made wrong.
4. `feature-list.json`: set `passes` to true only if the listed tests ran and passed in a full run. Never delete or soften a requirement.
5. `claude-progress.md`: what changed, what ran with which result, known problems, next task.
6. Tell the owner what is done, what is not, and the next step.

## Where to look

| Topic | File |
|---|---|
| Scope | `docs/product/prd.md` |
| Terms, states, invariants | `docs/domain/glossary.md`, `docs/domain/domain-model.md` |
| Accounts and postings | `docs/domain/accounting-model.md` |
| Modules, capture sequence, crash table | `docs/architecture/overview.md`, `docs/architecture/payment-capture.md` |
| Webhook format and signature | `docs/architecture/webhook-contract.md` |
| Decisions and rejected alternatives | `docs/architecture/adr/` |
| Schema, migration policy | `docs/database/` |
| Threats, who may call what | `docs/security/` |
| Test rules, failure catalogue | `docs/testing/strategy.md` |
| Running locally | `docs/operations/local-development.md` |
| Operating it: quarantine, wrong entries, failures | `docs/operations/runbook.md` |
