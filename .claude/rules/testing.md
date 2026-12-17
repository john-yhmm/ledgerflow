---
paths:
  - "backend/src/test/**"
  - "docs/testing/**"
  - "scripts/verify.sh"
  - "feature-list.json"
---

# Testing

- Write the test first and see it fail for the expected reason.
- `*Test` needs no Docker. `*IT` extends `DatabaseTest` and runs on real PostgreSQL.
- Never `@Transactional`, `@DataJpaTest` or `@JdbcTest` on a database test. The rollback hides everything that happens at commit, including the balance trigger.
- Connect as `ledgerflow_app`. Use the owner or superuser connection only where the test says why.
- A rejection test checks SQLSTATE and constraint name, and has a valid twin that succeeds.
- Force races: hold the lock, wait until `pg_stat_activity` shows the other session waiting, release. No `Thread.sleep` as synchronisation.
- Declare the expected captures as literal amounts, the amounts left in suspense, and the number of corrections and releases if there are any. `LedgerOracle` compares them after each test.
- Do not compute the expected value with the code under test.
- For each protection: remove it, see the test fail, restore it, record it in the engineering note.
- Never weaken a test, raise a timeout or add a retry to get a pass without explaining the cause.
- Report only results you produced. `verify.sh quick` is partial.
