---
paths:
  - "backend/db/**"
  - "backend/src/**/*Repository.java"
  - "backend/src/**/*Store.java"
  - "backend/src/**/*Journal*.java"
  - "docs/database/**"
---

# Database

- A committed migration never changes. Fix it with the next one.
- Grant privileges in the migration that creates the table, naming the columns for insert and update. Never `ALTER DEFAULT PRIVILEGES`.
- Trigger functions `SET search_path = pg_catalog, pg_temp` and use schema-qualified names.
- `sum()` over no rows is NULL, and `IF NULL THEN` does not run. Wrap sums in `coalesce(..., 0)`.
- `NOT NULL` on every column unless the missing value has a meaning that is written down.
- Isolation is READ COMMITTED. Protect a rule with a row lock, a status check in the `UPDATE`, or a unique key. A plain read followed by a write protects nothing.
- Lock order: inbox or outbox row first, then the advisory lock on provider and payment id (`Suspense.lock`), then payment, then journal. Code that captures, books to suspense, releases or closes takes the ones it needs, in this order.
- Claims use `FOR UPDATE SKIP LOCKED`, count the attempt and commit before the work begins.
- `attempts` never decreases. It identifies the claim.
- Add an index when a query needs it, and name the query.
- A deferred constraint runs at the commit at the latest, not only then: any writer can run it early with `SET CONSTRAINTS` and go on writing. It must refuse incomplete data.
- Raised errors carry an SQLSTATE and a constraint name, so tests and code can tell them apart.
