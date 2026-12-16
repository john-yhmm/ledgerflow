# Local development

## What you need

JDK 25, Docker, and `git`, `jq`, `curl`, `openssl`, `python3`. Maven is not needed: `backend/mvnw` downloads the right version and checks its checksum. A global `mvn` may run on another JDK and is refused by the build.

## First time

```bash
./init.sh
```

It checks the tools, writes `.env` with generated secrets, starts PostgreSQL, runs the migrations, builds the application and starts it once to see that it becomes healthy. Run it again at any time. It adds missing values to `.env` and never changes existing ones.

## Daily use

| Task | Command |
|---|---|
| Run the application | `./scripts/run-app.sh` |
| Run new migrations | `./scripts/migrate.sh` |
| Quick check, no Docker | `./scripts/verify.sh quick` |
| Full check | `./scripts/verify.sh full` |
| One database test class | `cd backend && ./mvnw verify -Dit.test=DatabaseRolesIT` |
| Format the code | `cd backend && ./mvnw spotless:apply` |
| Stop PostgreSQL, keep the data | `docker compose stop` |
| Delete the local database | `docker compose down --volumes` |

Test output is in `backend/target/surefire-reports` and `backend/target/failsafe-reports`, in the files ending in `-output.txt`.

## Addresses

| What | Where |
|---|---|
| Application | http://127.0.0.1:8080 |
| PostgreSQL | 127.0.0.1:55432, database `ledgerflow` |

Both listen on this machine only. Port 55432 avoids a conflict with a PostgreSQL that is already installed.

## Logins

| Login | Password in `.env` | Used by |
|---|---|---|
| `operator` (HTTP Basic) | `LEDGERFLOW_OPERATOR_PASSWORD` | You, against the API |
| `ledgerflow_app` | `LEDGERFLOW_APP_PASSWORD` | The application |
| `ledgerflow_owner` | `LEDGERFLOW_OWNER_PASSWORD` | Migrations only |
| `postgres` | `POSTGRES_PASSWORD` | Creating the roles, once |

`run-app.sh` removes the last two from the application's environment.

To look at the data as the application sees it:

```bash
docker compose exec postgres psql --username=ledgerflow_app ledgerflow
```

## Common problems

| Symptom | Cause and fix |
|---|---|
| `password authentication failed` | `.env` was deleted and created again, but the database still has the old passwords. Delete the local database and run `./init.sh`. |
| `Committed migrations never change` | A committed migration was edited. Restore it with `git checkout -- <file>` and add a new migration. |
| `Something already answers on 127.0.0.1:8080` | Another program uses the port. Stop it. |
| Changes in `backend/db/bootstrap` have no effect | That script runs only when the database is created. Delete the local database and run `./init.sh`. |
