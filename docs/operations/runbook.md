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

Their captured money is usually in the books, on account 2900, until somebody finds out whose it is. Look at the list:

```bash
./scripts/api.sh GET '/api/v1/provider-events?status=QUARANTINED' | jq
```

| Field | Meaning |
|---|---|
| `count` | All quarantined events. The list shows 100; add `&offset=100` for the next ones. |
| `capturesInSuspense` | Captured money on account 2900. Each capture is counted once, however many events report it. |
| `capturesNotInLedger` | Captured money that is **not** in the books, for each currency. Normally only other currencies than THB. Anything in THB means that booking failed, a bug, or an event from before the suspense account: requeue it, except for `DATABASE_REJECTED`. |
| `unclear` | Events that may also be about money but are not in that sum |
| `events[].paymentStatus`, `inSuspense` | CAPTURED and not in suspense: the problem has been solved by another event. CAPTURED and in suspense: this is other money. |
| `events[].captureClosed` | Its money was closed with another event before. This report came later and is not booked again. Close it as well, or, if the closing was a mistake, register the payment and requeue it. |
| `events[].registeredAmountMinor`, `reportedAmountMinor` | What we expected and what the provider says |

| `reasonCode` | Meaning | What to do |
|---|---|---|
| `AMOUNT_MISMATCH` | The provider captured another amount or currency than we registered | Find out which one is right. If the provider is right, [accept the amount](#accept-another-amount). The registered amount cannot be changed, so a requeue ends here again. |
| `SECOND_CAPTURE` | The provider reports another capture of a payment that is already captured, at another time | Compare both times with the provider. The customer may have been charged twice and may need a refund. If the provider has given the second charge back, [close the event](#close-an-event). If it still holds the money, leave it in suspense. |
| `TYPE_NOT_SUPPORTED` | An event we cannot book, with an amount. A refund, for example. | The ledger does not contain it. Book it outside LedgerFlow, then close the event. |
| `ATTEMPTS_EXHAUSTED`, `lastError` is `PAYMENT_NOT_REGISTERED` | Nobody registered this payment | Register it, then requeue |
| `ATTEMPTS_EXHAUSTED`, other or no `lastError` | The same technical problem ten times, or an event that kills the process | Read the logs for its correlation id. Fix the cause, then requeue. |
| `DATABASE_REJECTED` | A bug. With `lastError` `23505`, the last protection against double posting was reached. | Do not requeue. Keep the logs and find out how two captures could get this far. Close it only once you know whether its money is in the books. |
| `UNREADABLE`, `..._INVALID`, `TIME_IN_FUTURE`, `TIME_BEFORE_BOOKS` | The provider sent something that does not follow the contract | Ask the provider. A requeue reads the same bytes again and cannot help unless our code has changed. If the provider confirms that it means nothing, close it. |

Requeue with a reason. It is stored together with your name:

```bash
./scripts/api.sh POST /api/v1/provider-events/EVENT_ID/requeue '{"reason": "payment was registered late"}'
```

### Close an event

For an event that will never be processed. **This cannot be undone.**

Close an event with captured money only if the provider does **not** owe it to us: it was never captured, or it was given back to the customer. If the provider holds the money or will pay it to us, leave it in suspense.

1. Repeat the amount the list shows in `reportedAmountMinor`, and leave it out if there is none.
2. Say in the reason why nobody owes the money, or why the event means nothing:

   ```bash
   ./scripts/api.sh POST /api/v1/provider-events/EVENT_ID/close '{"amountMinor": 100000, "reason": "simpay says this was a test capture"}'
   ```

The event leaves the list. If no other open event reports the same capture, the money leaves suspense: its entry is reversed, counting today. If another event still reports it, close that one too.

| Answer | Meaning |
|---|---|
| 204 | Closed |
| 409 `AMOUNT_NOT_CONFIRMED` | The event reports another amount, or none |
| 409 `EVENT_NOT_QUARANTINED` | Somebody requeued, accepted or closed it already |
| 500 | It is not known whether it was closed. Look at the list, then repeat; repeating is safe. |

The audit row is the record of a closing. The log line is written just before the commit, so it can also appear for a closing whose commit failed.

Closed events are not in the API:

```bash
docker compose exec postgres psql --username=postgres ledgerflow -c \
  "SELECT e.id, e.webhook_id, e.reason_code, e.reported_amount_minor, e.reported_currency, a.operator, a.reason, a.performed_at
   FROM payments.provider_event e JOIN audit.operator_action a ON a.subject_id = e.id AND a.action = 'PROVIDER_EVENT_CLOSED'
   ORDER BY a.performed_at DESC"
```

A real capture that was closed by mistake comes back only if the provider reports it again under a new webhook id. Then register the payment and requeue that event, or accept it.

### Accept another amount

Only if the provider really captured that amount **for this payment**. This cannot be undone.

1. Compare `reportedAmountMinor` with `registeredAmountMinor`, and ask the provider or the merchant why they differ.
2. Repeat the reported amount and give the reason:

   ```bash
   ./scripts/api.sh POST /api/v1/provider-events/EVENT_ID/accept '{"amountMinor": 90000, "reason": "the customer used a voucher"}'
   ```

The payment is then CAPTURED with that amount, the money leaves suspense, and the merchant is told the captured amount.

| Answer | Meaning |
|---|---|
| 204 | Accepted |
| 409 `AMOUNT_NOT_CONFIRMED` | The provider reported another amount than you wrote |
| 409 `PAYMENT_ALREADY_CAPTURED` | Another report was applied first. This is other money and stays in suspense. |
| 409 `EVENT_CANNOT_BE_ACCEPTED` | Not an `AMOUNT_MISMATCH` in THB. If it is one, it was stored by an older version without its time: requeue it first. |
| 409 `EVENT_NOT_QUARANTINED` | Somebody requeued or accepted it already |

Other events about the same capture stay in the list. Requeue them; they are recognised as repetitions.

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

## Create an order

Register each seller once, and keep its id. Names need not be unique, so choose sellers by id:

```bash
./scripts/api.sh POST /api/v1/sellers '{"name": "Siam Tea House"}' | jq
```

Then create the order. This also registers its payment, for the total of the items:

```bash
./scripts/api.sh POST /api/v1/orders '{
  "orderReference": "order-1001", "provider": "simpay", "providerPaymentId": "pay_1001", "currency": "THB",
  "items": [
    {"sellerId": "SELLER_ID", "description": "green tea", "quantity": 2, "unitPriceMinor": 25000},
    {"sellerId": "OTHER_SELLER_ID", "description": "teapot", "quantity": 1, "unitPriceMinor": 80000}]}' | jq
```

The answer has the order's `id`, its `totalMinor` and its `paymentId`. If the answer is lost, do not send the request again blindly. Look for the order first:

```bash
./scripts/api.sh GET '/api/v1/orders?orderReference=order-1001' | jq
```

| Code | Meaning |
|---|---|
| `ORDER_ALREADY_EXISTS` | An order with this reference exists. Read it; it may be your own earlier request. |
| `PAYMENT_ALREADY_REGISTERED` | The provider payment id is taken, by an order or by a payment registered on its own. Nothing was stored. |
| `ORDER_SELLER_NOT_FOUND` | An item names a seller that does not exist. Nothing was stored. |
| `PROVIDER_UNKNOWN`, `AMOUNT_TOO_LARGE`, 400 with `errors` | The request itself is wrong. Nothing was stored. |
| `REQUEST_TOO_LARGE` | The body is larger than 256 KiB. An order of 100 items is far below that. |

An order cannot be changed or cancelled. A wrong order needs a new order under a new reference and a new provider payment id. The wrong one stays.

If the provider captures another amount than the order total and you [accept it](#accept-another-amount), the books are right, but fulfilment (LF-014, not built yet) will not handle that order: it handles only orders whose payment was captured at exactly the total. Such an order has to be settled through a refund.

## Follow one payment

Each stored webhook has a correlation id. It is in the inbox row, the journal entries it caused, the outbox event and the log lines. A correction has an id of its own:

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

`totalDebitMinor` and `totalCreditMinor` are always equal, because PostgreSQL refuses anything else. They grow with each correction and each release from suspense, so use `balanceMinor` to see how much money there is. That alone does not prove that the books are right: a missing capture leaves them equal as well.

To compare with the provider, take account 1100 and add `capturesNotInLedger` for THB. Money in suspense is already part of 1100. Four things make the comparison rough:

- 1100 is the amount **before** provider fees. The provider's statement shows it after fees.
- Events counted in `unclear` are not included.
- While anything is in suspense, 1100 can be too high: a report with and one without a time may mean the same money.
- Captures still waiting for their payment are in neither number.

Real reconciliation is a separate feature (LF-017).

## Never

- Do not change or delete rows in `ledger`, and do not disable its triggers. [Correct the entry](#a-ledger-entry-is-wrong).
- Do not reset `attempts`. It tells old and new attempts apart.
- Do not close money that the provider will still pay us. It would be missing from the books.
- Do not edit a migration that has been committed.
