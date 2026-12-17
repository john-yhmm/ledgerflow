# Migration policy

Migrations live in `backend/db/migration` and run through the Flyway Maven plugin as `ledgerflow_owner`. The application never runs them. [ADR 0010](../architecture/adr/0010-separate-database-roles-with-migrations-outside-the-application.md) explains why.

## Rules

1. **A committed migration never changes.** Fix a mistake with a new migration. Another database may already have run the old one.
2. **One purpose per migration**, named `V<number>__<what_it_does>.sql`.
3. **Grant privileges in the migration that creates the table.** Name the columns the application may insert or update. Never use `ALTER DEFAULT PRIVILEGES`: it would open future tables without anyone deciding to.
4. **Trigger functions set `search_path = pg_catalog, pg_temp`** and write table names with their schema. Otherwise a temporary table with the same name could be read in place of the real one.
5. **Never disable a ledger trigger to change posted rows.** Post a reversal.
6. **Stop the application before migrating, and start the new version afterwards.** An old version on a new schema can fail in ways that look like bugs. After `V15`, for example, it would quarantine every capture as `DATABASE_REJECTED`. Migrating without a stop is not supported. `init.sh` and `scripts/migrate.sh` refuse to run while something uses port 8080 on this machine. They cannot see an application elsewhere.

## How rule 1 is enforced

| Check | Catches |
|---|---|
| Claude Code hook | Edits by Claude's file tools to a committed migration |
| `scripts/verify.sh` | Any committed migration whose content differs from the commit that added it, or that was deleted |
| Flyway checksums | A changed migration on a database that already ran it |

Flyway alone is not enough: test databases start empty, so they would accept a rewritten migration without complaint.

## Roles come first

`backend/db/bootstrap/01-roles.sh` creates both roles, their time limits and the database privileges. It runs once, as superuser, when the PostgreSQL data directory is created. Tests use the same script, so they run with the same privileges as the real application.

Changing that script does not affect an existing database. Recreate the local one with `docker compose down -v`, which **deletes its data**.
