# Architecture decisions

One file per decision. An accepted record is not rewritten; a new one replaces it and says so.

| # | Decision |
|---|---|
| 0001 | [Build a modular monolith](0001-build-a-modular-monolith.md) |
| 0002 | [Use PostgreSQL for data, queues and locking; no message broker](0002-use-postgresql-for-data-queues-and-locking-no-message-broker.md) |
| 0003 | [Store money as whole minor units](0003-store-money-as-whole-minor-units.md) |
| 0004 | [Enforce ledger rules in the database](0004-enforce-ledger-rules-in-the-database.md) |
| 0005 | [Post captures to a holding account and defer commission](0005-post-captures-to-a-holding-account-and-defer-commission.md) |
| 0006 | [Store webhooks first, process them later](0006-store-webhooks-first-process-them-later.md) |
| 0007 | [Write the outbox by hand and publish over HTTP](0007-write-the-outbox-by-hand-and-publish-over-http.md) |
| 0008 | [Use READ COMMITTED with explicit row locks](0008-use-read-committed-with-explicit-row-locks.md) |
| 0009 | [Use JPA for Payment and SQL for everything else](0009-use-jpa-for-payment-and-sql-for-everything-else.md) |
| 0010 | [Separate database roles, with migrations outside the application](0010-separate-database-roles-with-migrations-outside-the-application.md) |
| 0011 | [Sign webhooks with the Standard Webhooks scheme](0011-sign-webhooks-with-the-standard-webhooks-scheme.md) |
| 0012 | [Number the entries of a fact, and correct by reversal](0012-number-the-entries-of-a-fact.md) |
| 0013 | [Book unmatched captures to a suspense account, once per capture](0013-book-unmatched-captures-to-suspense.md) |
| 0014 | [Let an operator close a quarantined event, and its money with the last one](0014-close-quarantined-events.md) |
| 0015 | [Put orders in a module of their own, tied by the database to one new payment](0015-orders-own-module-tied-to-one-new-payment.md) |
