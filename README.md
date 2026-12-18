# LedgerFlow

LedgerFlow is an educational simulation of the money side of a marketplace: it receives payment-provider events, records payments, and posts them to a double-entry ledger.

The problem it studies:

> How can a financial platform stay correct when external events are duplicated, delayed, reordered or ambiguous, and when its own processes crash?

**It is a simulation.** It never handles real money, real cards or real customers. The accounting model is a simplification that no accountant has reviewed, and it claims no compliance with any standard.

## Status

The first milestone is complete: from a signed provider webhook to a captured payment, a balanced ledger entry and a signed notification to the merchant. Captured money that fits no payment is kept on a suspense account until it is matched or an operator closes it, and wrong ledger entries can be corrected by a reversal and a new entry. Refunds, settlement, payouts and reconciliation are not built.

[feature-list.json](feature-list.json) shows what is done and what is planned, and [claude-progress.md](claude-progress.md) the current state. Each acceptance step of a finished feature names the test that proves it, or says that it was checked by hand. The same full check runs locally and on GitHub.

## Run it

You need JDK 25, Docker, `jq`, `curl`, `openssl` and `python3`. Details: [docs/operations/local-development.md](docs/operations/local-development.md).

```bash
./init.sh                  # checks tools, completes .env, starts PostgreSQL, migrates, smoke-tests the app
./scripts/run-app.sh       # runs the application on http://127.0.0.1:8080
./scripts/demo.sh          # in a second terminal: duplicates, reordering and forgeries against it
./scripts/verify.sh quick  # format, compile, unit tests, module rules (no Docker)
./scripts/verify.sh full   # everything, against a real PostgreSQL
```

## Read it

| If you want | Start here |
|---|---|
| What it does and does not do | [docs/product/prd.md](docs/product/prd.md) |
| The accounting, with worked examples | [docs/domain/accounting-model.md](docs/domain/accounting-model.md) |
| The architecture | [docs/architecture/overview.md](docs/architecture/overview.md) |
| How one payment is processed, and what happens in a crash | [docs/architecture/payment-capture.md](docs/architecture/payment-capture.md) |
| What a webhook must look like | [docs/architecture/webhook-contract.md](docs/architecture/webhook-contract.md) |
| Why it is built this way | [docs/architecture/adr/](docs/architecture/adr/) |
