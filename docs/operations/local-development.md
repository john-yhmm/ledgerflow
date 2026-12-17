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
| Call the operator API | `./scripts/api.sh GET /api/v1/ledger/trial-balance` |
| See what was posted for a payment | `./scripts/api.sh GET /api/v1/ledger/payment-captures/PAYMENT_ID` |
| Correct a wrong entry | See the [runbook](runbook.md#a-ledger-entry-is-wrong) |
| Play a provider or a merchant | `./scripts/simulator.sh help` |
| Stop PostgreSQL, keep the data | `docker compose stop` |
| Delete the local database | `docker compose down --volumes` |

Test output is in `backend/target/surefire-reports` and `backend/target/failsafe-reports`, in the files ending in `-output.txt`.

## Demo

In one terminal:

```bash
./scripts/run-app.sh
```

In another:

```bash
./scripts/demo.sh
```

The demo registers a payment of THB 1,000.00. The simulated provider then sends the capture three times at once, again under another id, and "authorized" after that. It also sends a webhook that was changed after signing and one that is an hour old. The script ends with `OK` if there is one CAPTURED payment, 100,000 satang more on account 2100, and one notification at the merchant.

### See it survive a crash

1. Start the application and the merchant: `./scripts/simulator.sh receive --refuse=3`.
2. Register a payment and send its capture, as `demo.sh` does.
3. Kill the application while the merchant is refusing: `kill -9 $(lsof -t -i tcp:8080 -s tcp:listen)`.
4. Start it again. The notification arrives with the same id as before, and the trial balance has not changed.

The automated version, which kills the application inside an open transaction, is `CrashRecoveryIT`.

## Addresses

| What | Where |
|---|---|
| Application | http://127.0.0.1:8080 |
| PostgreSQL | 127.0.0.1:55432, database `ledgerflow` |
| Simulated merchant | http://127.0.0.1:8090 |

Both listen on this machine only. Port 55432 avoids a conflict with a PostgreSQL that is already installed.

## Logins

| Login | Password in `.env` | Used by |
|---|---|---|
| `operator` (HTTP Basic) | `LEDGERFLOW_OPERATOR_PASSWORD` | You, against the API |
| `ledgerflow_app` | `LEDGERFLOW_APP_PASSWORD` | The application |
| `ledgerflow_owner` | `LEDGERFLOW_OWNER_PASSWORD` | Migrations only |
| `postgres` | `POSTGRES_PASSWORD` | Creating the roles, once |

The two webhook secrets are in `.env` as well: `LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS` for webhooks we receive, `LEDGERFLOW_MERCHANT_WEBHOOK_SECRET` for notifications we send.

`run-app.sh` removes the `ledgerflow_owner` and `postgres` passwords from the application's environment.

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
| `Could not resolve placeholder 'LEDGERFLOW_...'` | `.env` is older than the code. Run `./init.sh`; it adds what is missing. |
| `relation ... does not exist` or a schema validation error at start | New migrations have not run. Run `./scripts/migrate.sh`. |
| Changes in `backend/db/bootstrap` have no effect | That script runs only when the database is created. Delete the local database and run `./init.sh`. |
