package io.ledgerflow.payments;

import io.ledgerflow.ledger.PaymentCapture;
import io.ledgerflow.payments.ProviderReport.Authorized;
import io.ledgerflow.payments.ProviderReport.Captured;
import io.ledgerflow.payments.ProviderReport.Failed;
import io.ledgerflow.shared.Money;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.Currency;
import java.util.UUID;
import org.hibernate.annotations.Generated;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** A payment we expect, and the most advanced state the provider has reported for it. */
@Entity
@Table(schema = "payments", name = "payment")
class Payment {

    enum Outcome {
        CHANGED,
        /** A repeated or outdated report. Nothing to do. */
        UNCHANGED,
        /** Captured, but not what we expect. A person has to look at it. */
        WRONG_AMOUNT,
        /** Captured before at another time: the provider may have taken the money twice. */
        SECOND_CAPTURE
    }

    @Id
    private UUID id;

    @Column(updatable = false)
    private String provider;

    @Column(updatable = false)
    private String providerPaymentId;

    @Column(updatable = false)
    private String orderReference;

    @Column(updatable = false)
    private long amountMinor;

    @Column(updatable = false, length = 3)
    @JdbcTypeCode(SqlTypes.CHAR)
    private String currency;

    @Enumerated(EnumType.STRING)
    private PaymentStatus status;

    @Column(insertable = false)
    private Instant capturedAt;

    @Version
    private Long version;

    @Generated
    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    protected Payment() {}

    static Payment expect(String provider, String providerPaymentId, String orderReference, Money amount) {
        var payment = new Payment();
        payment.id = UUID.randomUUID();
        payment.provider = provider;
        payment.providerPaymentId = providerPaymentId;
        payment.orderReference = orderReference;
        payment.amountMinor = amount.minorUnits();
        payment.currency = amount.currency().getCurrencyCode();
        payment.status = PaymentStatus.PENDING;
        return payment;
    }

    /**
     * The status does not depend on the order or the number of reports, because it is the highest rank reported so far.
     * The caller must hold the row lock: two threads that both see a lower status would both get CHANGED.
     */
    Outcome apply(ProviderReport report) {
        return switch (report) {
            case Authorized() -> raiseTo(PaymentStatus.AUTHORIZED);
            case Failed() -> raiseTo(PaymentStatus.FAILED);
            case Captured(Money amount, Instant at) -> capture(amount, at);
        };
    }

    private Outcome capture(Money amount, Instant at) {
        if (!amount.equals(expectedAmount())) {
            return Outcome.WRONG_AMOUNT;
        }
        if (status == PaymentStatus.CAPTURED) {
            return at.equals(capturedAt) ? Outcome.UNCHANGED : Outcome.SECOND_CAPTURE;
        }
        capturedAt = at;
        return raiseTo(PaymentStatus.CAPTURED);
    }

    private Outcome raiseTo(PaymentStatus reported) {
        if (reported.compareTo(status) <= 0) {
            return Outcome.UNCHANGED;
        }
        status = reported;
        return Outcome.CHANGED;
    }

    /**
     * Whether a report describes the capture that we know already.
     *
     * @param at null if the report gives no usable time. Payment and amount then have to be enough.
     */
    boolean isCapturedWith(Money amount, Instant at) {
        return status == PaymentStatus.CAPTURED
                && amount.equals(expectedAmount())
                && (at == null || at.equals(capturedAt));
    }

    /** What the ledger has to know. Posting and correcting use the same facts, or a correction would invent a difference. */
    PaymentCapture asCapture(UUID correlationId) {
        return new PaymentCapture(id, expectedAmount(), capturedAt, correlationId);
    }

    UUID id() {
        return id;
    }

    String provider() {
        return provider;
    }

    String providerPaymentId() {
        return providerPaymentId;
    }

    String orderReference() {
        return orderReference;
    }

    Money expectedAmount() {
        return new Money(amountMinor, Currency.getInstance(currency));
    }

    PaymentStatus status() {
        return status;
    }

    Instant capturedAt() {
        return capturedAt;
    }

    long version() {
        return version;
    }

    Instant createdAt() {
        return createdAt;
    }
}
