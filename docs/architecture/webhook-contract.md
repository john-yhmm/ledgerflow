# Webhook contract

Both directions use the [Standard Webhooks](https://www.standardwebhooks.com) scheme. The simulator is written from this page and shares no code with the backend.

## Signature

| Header | Content |
|---|---|
| `webhook-id` | Identifies the message. The same when it is sent again. 1 to 64 letters, digits, `_` or `-`. |
| `webhook-timestamp` | Time of this delivery attempt, in seconds since 1970 |
| `webhook-signature` | `v1,` and the signature in base64. Up to five, separated by spaces. |

The signature is HMAC-SHA256 over the bytes `<id>.<timestamp>.<body>`. The key is the base64-decoded part of the secret after `whsec_`.

## From the provider to LedgerFlow

`POST /webhooks/simpay`, `Content-Type: application/json`, at most 65,536 bytes.

```json
{
  "type": "payment.captured",
  "timestamp": "2026-12-01T03:00:00Z",
  "data": { "paymentId": "pay_1", "amountMinor": 100000, "currency": "THB" }
}
```

| Field | Rule |
|---|---|
| `type` | `payment.authorized`, `payment.failed` or `payment.captured`. Another type is stored and ignored. If it carries `data.amountMinor`, it is put aside for an operator, because it may move money. |
| `timestamp` | When the event happened, with a UTC offset. Not the time of delivery. **The same event always has the same time.** A capture of a payment at another time counts as another charge, also if the time cannot be true. Not before 2026. |
| `data.paymentId` | The provider payment id used at registration |
| `data.amountMinor` | Whole satang. Required for `payment.captured`. |
| `data.currency` | Required for `payment.captured` |

Unknown fields are ignored, because a provider may add some.

| Answer | Meaning | The provider should |
|---|---|---|
| 200 | The exact bytes are stored, now or earlier | stop |
| 401 | Rejected. The answer does not say why; our log does. | fix it; sending the same again will not help |
| 413, 415 | Too large, or not JSON | fix it |
| 503 | Could not be stored | send it again with the same id |

A 200 does not mean that the content made sense. Content is checked later, and problems appear in the operator's list of quarantined events.

## From LedgerFlow to the merchant

`POST` to `LEDGERFLOW_MERCHANT_URL`, signed the same way with another secret, `LEDGERFLOW_MERCHANT_WEBHOOK_SECRET`.

```json
{
  "type": "payment.captured",
  "timestamp": "2026-12-01T03:00:00Z",
  "data": {
    "paymentId": "3f1c...",
    "orderReference": "order-1",
    "amountMinor": 100000,
    "currency": "THB",
    "paymentVersion": 1
  }
}
```

`timestamp` is the time of the capture. `amountMinor` is what was really captured. It differs from the registered amount if an operator accepted that; nothing else in the message points it out. `paymentId` is LedgerFlow's own id, not the provider's.

What the merchant has to do:

- Check the signature over the raw bytes, and the timestamp.
- **Remember the `webhook-id` and ignore one it already knows.** Delivery is at least once. If an answer is lost, the same notification comes again with the same id.
- Answer 2xx within five seconds, and do slow work afterwards. Anything else counts as "not delivered": other codes, redirects, a timeout, a lost connection.
- Not rely on the order. `paymentVersion` goes up with every change of a payment, and gaps are normal.

There are 15 attempts in about 5.4 hours. After that the notification is DEAD and an operator has to requeue it.

## Replacing the provider's secret

1. Put the new secret in front of the old one: `LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS=whsec_new,whsec_old`, and restart.
2. Switch the provider to the new secret.
3. When `key_id` on new rows in `payments.provider_event` shows only the new key, remove the old one and restart.
