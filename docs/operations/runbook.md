# Runbook

For the operator of a running application. Commands assume the repository as the current directory.

## Is everything well?

| Metric (`/actuator/prometheus`) | Healthy | If not |
|---|---|---|
| `ledgerflow_inbox_oldest_waiting_seconds` | Close to 0 | [Events are not processed](#events-are-not-processed). Up to about 31 minutes are normal for a capture whose payment is not registered yet. After a requeue, it shows the full age of that event. |
| `ledgerflow_inbox_quarantined` | 0 | [Events are quarantined](#events-are-quarantined) |
| `ledgerflow_inbox_failed_after_capture` | Does not grow | Ask the provider why it reports a failure after a capture. If it means "taken back", the ledger is wrong. |
| `ledgerflow_outbox_oldest_waiting_seconds` | Close to 0 | [The merchant is not told](#the-merchant-is-not-told) |
| `ledgerflow_outbox_dead` | 0 | [The merchant is not told](#the-merchant-is-not-told) |
| `ledgerflow_webhooks_total{result="not_stored"}` | Does not grow | The database did not answer. The provider sends these again by itself. |
| `ledgerflow_webhooks_total{result="rejected_..."}` | Does not grow | [Webhooks are rejected](#webhooks-are-rejected) |

No alerting is set up. These are the numbers to alert on.

## Events are quarantined

Money may be involved that is **not in the ledger**. Look at the list:

```bash
./scripts/api.sh GET '/api/v1/provider-events?status=QUARANTINED' | jq
```

| Field | Meaning |
|---|---|
| `count` | All quarantined events. The list shows 100; add `&offset=100` for the next ones. |
| `capturesNotInLedger` | Captured money we have not posted, for each currency. Repetitions are counted once, and captures that were posted later are left out. |
| `unclear` | Events that may also be about money but are not in that sum |
| `events[].paymentStatus` | The state of the payment now. CAPTURED often means that the problem has been solved by a later event. |

| `reasonCode` | Meaning | What to do |
|---|---|---|
| `AMOUNT_MISMATCH` | The provider captured another amount or currency than we registered | Find out which one is right. The registered amount cannot be changed, so a requeue ends here again. Book it outside LedgerFlow until the suspense account exists (LF-012). |
| `SECOND_CAPTURE` | The provider reports another capture of a payment that is already captured, at another time | Compare both times with the provider. The customer may have been charged twice and may need a refund. |
| `TYPE_NOT_SUPPORTED` | An event we cannot book, with an amount. A refund, for example. | The ledger does not contain it. Book it outside LedgerFlow. |
| `ATTEMPTS_EXHAUSTED`, `lastError` is `PAYMENT_NOT_REGISTERED` | Nobody registered this payment | Register it, then requeue |
| `ATTEMPTS_EXHAUSTED`, other or no `lastError` | The same technical problem ten times, or an event that kills the process | Read the logs for its correlation id. Fix the cause, then requeue. |
| `DATABASE_REJECTED` | A bug. With `lastError` `23505`, the last protection against double posting was reached. | Do not requeue. Keep the logs and find out how two captures could get this far. |
| `UNREADABLE`, `..._INVALID`, `TIME_IN_FUTURE`, `TIME_BEFORE_BOOKS` | The provider sent something that does not follow the contract | Ask the provider. A requeue reads the same bytes again and cannot help unless our code has changed. |

Requeue with a reason. It is stored together with your name:

```bash
./scripts/api.sh POST /api/v1/provider-events/EVENT_ID/requeue '{"reason": "payment was registered late"}'
```

An event cannot be closed without processing it. That is a known gap (LF-025).

## Events are not processed

1. Is the application running? `curl -s http://127.0.0.1:8080/actuator/health`
2. Read the log for `waits for its payment to be registered`. That is not a fault: register the payment.
3. Read the log for `could not be recorded` and `failed at attempt`.
4. Look for long waits in the database:

   ```bash
   docker compose exec postgres psql --username=postgres ledgerflow -c \
     "SELECT pid, state, wait_event_type, now() - xact_start AS open_for, left(query, 60) FROM pg_stat_activity WHERE usename = 'ledgerflow_app'"
   ```

   PostgreSQL ends any transaction of the application after 15 seconds, so a frozen worker cannot block the others for long.

An event that a dead process had claimed is taken again after 60 seconds. Nothing has to be done.

## The merchant is not told

```bash
./scripts/api.sh GET '/api/v1/outbox-events?status=DEAD' | jq
```

| `lastError` | Meaning |
|---|---|
| `HTTP_401` | The secrets differ |
| `HTTP_3xx` | The address has moved. Change `LEDGERFLOW_MERCHANT_URL`; redirects are not followed. |
| `HTTP_5xx` | A problem at the merchant |
| `TIMEOUT` | No answer within five seconds. The merchant may have processed it. |
| `NO_ANSWER` | No connection, or it was lost. The merchant may have processed it. |

When the merchant works again, requeue each event with a reason. Sending twice is safe if the merchant ignores ids it already knows:

```bash
./scripts/api.sh POST /api/v1/outbox-events/EVENT_ID/requeue '{"reason": "merchant is back"}'
```

## Webhooks are rejected

The answer never says why. The log does, in `reason`:

| `reason` | Usual cause |
|---|---|
| `SIGNATURE_WRONG` | The provider uses another secret, something on the way changed the body, or it is a forgery |
| `TIMESTAMP_OUTSIDE_TOLERANCE` | A clock is wrong by more than five minutes, or an old webhook is being replayed |
| `HEADERS_MALFORMED` | The sender does not follow the contract |
| `PROVIDER_UNKNOWN` | A wrong path, or a provider that is not configured |

To replace a secret without rejecting webhooks, follow the [webhook contract](../architecture/webhook-contract.md#replacing-the-providers-secret).

## Follow one payment

Each stored webhook has a correlation id. It is in the inbox row, the first journal entry, the outbox event and the log lines. A correction has an id of its own:

```bash
docker compose exec postgres psql --username=ledgerflow_app ledgerflow -c \
  "SELECT id, correlation_id, webhook_id, event_type, status, reason_code, attempts, received_at
   FROM payments.provider_event WHERE provider_payment_id = 'PAYMENT_ID' ORDER BY received_at"
```

Then search the log for that id.

## A ledger entry is wrong

This is for entries that LedgerFlow booked wrongly, for example after a bug swapped two accounts. It is not for a wrong amount at registration.

1. **Fix the cause and deploy it first.** A correction uses the posting rules of the running version. If they are still wrong, it finds nothing to correct.
2. Look at the entry. `PAYMENT_ID` is the `id` from the registration.

   ```bash
   ./scripts/api.sh GET /api/v1/ledger/payment-captures/PAYMENT_ID | jq
   ```

3. Correct it, with a reason:

   ```bash
   ./scripts/api.sh POST /api/v1/payments/PAYMENT_ID/capture-entry/correct '{"reason": "release 12 swapped the accounts"}'
   ```

4. Look again: the wrong entry, its reversal and the new entry are all there.

| Answer | Meaning |
|---|---|
| 204 | Corrected |
| 409 `ENTRY_ALREADY_CORRECT` | This request posted nothing. If the first answer was lost, the first request did the work: look at the history. Also the answer if only the accounting day is wrong, which cannot be corrected. |
| 409 `PAYMENT_NOT_CAPTURED` | There is no entry to correct |
| 500 | It is not known whether something was posted. Look at the history, then repeat; repeating is safe. If it fails again and the last entry is a reversal, something other than LedgerFlow wrote to the ledger. Stop and find out what. |

The correction counts today, also if the mistake is from last month.

## Do the books agree?

```bash
./scripts/api.sh GET /api/v1/ledger/trial-balance | jq
```

`totalDebitMinor` and `totalCreditMinor` are always equal, because PostgreSQL refuses anything else. They grow with each correction, so use `balanceMinor` to see how much money there is. That alone does not prove that the books are right: a missing capture leaves them equal as well.

To compare with the provider, take account 1100 and add `capturesNotInLedger` for THB. Three things make the comparison rough:

- 1100 is the amount **before** provider fees. The provider's statement shows it after fees.
- Events counted in `unclear` are not included.
- Captures still waiting for their payment are in neither number.

Real reconciliation is a separate feature (LF-017).

## Never

- Do not change or delete rows in `ledger`, and do not disable its triggers. [Correct the entry](#a-ledger-entry-is-wrong).
- Do not reset `attempts`. It tells old and new attempts apart.
- Do not edit a migration that has been committed.
