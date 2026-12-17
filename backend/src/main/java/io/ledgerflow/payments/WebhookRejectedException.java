package io.ledgerflow.payments;

/** The reason is for our log. The sender is told only that the webhook was rejected. */
class WebhookRejectedException extends RuntimeException {

    enum Reason {
        PROVIDER_UNKNOWN,
        HEADERS_MALFORMED,
        TIMESTAMP_OUTSIDE_TOLERANCE,
        SIGNATURE_WRONG
    }

    private final Reason reason;

    WebhookRejectedException(Reason reason) {
        super(reason.name());
        this.reason = reason;
    }

    Reason reason() {
        return reason;
    }
}
