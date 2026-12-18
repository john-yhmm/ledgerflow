package io.ledgerflow.payments;

import io.ledgerflow.payments.WebhookVerifier.VerifiedWebhook;
import io.ledgerflow.shared.Backoff;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The stored webhooks and the state of their processing.
 *
 * <p>Each method is one statement. Called without a transaction it commits by itself; called by {@link EventProcessor}
 * it is part of that transaction.
 */
@Component
class Inbox {

    private static final Logger log = LoggerFactory.getLogger(Inbox.class);

    /** Far longer than the 15 seconds PostgreSQL allows a transaction, so a claim rarely expires during the work. */
    private static final Duration CLAIM = Duration.ofSeconds(60);

    private static final Backoff RETRIES = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(10));

    private final JdbcClient database;

    Inbox(JdbcClient database) {
        this.database = database;
    }

    /** One attempt to process an event. {@code attempts} tells it apart from all earlier and later ones. */
    record Claim(
            UUID id,
            int attempts,
            int attemptLimit,
            String provider,
            byte[] body,
            Instant receivedAt,
            UUID correlationId) {

        boolean isLast() {
            return attempts >= attemptLimit;
        }

        boolean isBeyondLimit() {
            return attempts > attemptLimit;
        }
    }

    /**
     * Stores a webhook. When this returns, it is committed.
     *
     * @return false if the same delivery was stored before
     */
    boolean store(VerifiedWebhook webhook, UUID correlationId) {
        return database.sql("""
                        INSERT INTO payments.provider_event
                            (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (provider, webhook_id, body_sha256) DO NOTHING""")
                        .params(
                                UUID.randomUUID(),
                                webhook.provider(),
                                webhook.webhookId(),
                                webhook.body(),
                                webhook.sentAt().atOffset(ZoneOffset.UTC),
                                webhook.signature(),
                                webhook.keyId(),
                                correlationId)
                        .update()
                == 1;
    }

    /**
     * Takes the next event that is due. The attempt is counted and committed here, before any work: an event that kills
     * the process has then still used up an attempt, and cannot come back forever.
     *
     * <p>Moving {@code next_attempt_at} hides the event from others for a while. If this process dies, it simply becomes
     * due again. {@code SKIP LOCKED} makes two workers take two different events and not wait for each other.
     */
    Optional<Claim> claimNext() {
        return database.sql("""
                        UPDATE payments.provider_event
                        SET attempts = attempts + 1, next_attempt_at = now() + make_interval(secs => ?)
                        WHERE id = (
                            SELECT id FROM payments.provider_event
                            WHERE status = 'RECEIVED' AND next_attempt_at <= now()
                            ORDER BY next_attempt_at
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                        RETURNING id, attempts, attempt_limit, provider, body, received_at, correlation_id""")
                .param(CLAIM.toSeconds())
                .query((row, number) -> new Claim(
                        row.getObject("id", UUID.class),
                        row.getInt("attempts"),
                        row.getInt("attempt_limit"),
                        row.getString("provider"),
                        row.getBytes("body"),
                        row.getTimestamp("received_at").toInstant(),
                        row.getObject("correlation_id", UUID.class)))
                .optional();
    }

    /**
     * Locks the event until the end of the transaction. This, and not the claim, is what keeps an event from being
     * applied twice: a claim can expire while its worker is still busy.
     *
     * @return false if another worker holds the event, has finished it, or has claimed it after us
     */
    boolean lock(Claim claim) {
        return database.sql("""
                        SELECT id FROM payments.provider_event
                        WHERE id = ? AND status = 'RECEIVED' AND attempts = ?
                        FOR UPDATE SKIP LOCKED""")
                .params(claim.id(), claim.attempts())
                .query(UUID.class)
                .optional()
                .isPresent();
    }

    void markProcessed(Claim claim, EventFacts facts) {
        finish(claim, facts, "PROCESSED", null, null);
    }

    void ignore(Claim claim, EventFacts facts, Reason reason) {
        finish(claim, facts, "IGNORED", reason, null);
    }

    /**
     * Ends the event and nothing more. {@link Suspense#quarantine} also books the money that it reports.
     *
     * @return false if the event was finished or claimed again in the meantime
     */
    boolean quarantine(Claim claim, EventFacts facts, Reason reason, String error) {
        var current = finish(claim, facts, "QUARANTINED", reason, error);
        if (current) {
            log.atWarn()
                    .addKeyValue("eventId", claim.id())
                    .addKeyValue("reason", reason)
                    .log("Event quarantined");
        }
        return current;
    }

    /**
     * Plans the next attempt. Does nothing if the event was finished or claimed again in the meantime: then this report
     * is outdated.
     *
     * @return whether the report was still current
     */
    boolean recordFailure(Claim claim, EventFacts facts, String error) {
        return database.sql("""
                        UPDATE payments.provider_event
                        SET next_attempt_at = now() + make_interval(secs => ?), last_error = ?,
                            event_type = ?, provider_payment_id = ?, reported_amount_minor = ?, reported_currency = ?,
                            occurred_at = ?
                        WHERE id = ? AND status = 'RECEIVED' AND attempts = ?""")
                        .params(
                                RETRIES.afterAttempt(claim.attempts()).toSeconds(),
                                error,
                                facts.type(),
                                facts.paymentId(),
                                facts.amountMinor(),
                                facts.currency(),
                                utc(facts.occurredAt()),
                                claim.id(),
                                claim.attempts())
                        .update()
                == 1;
    }

    private static OffsetDateTime utc(Instant time) {
        return time == null ? null : time.atOffset(ZoneOffset.UTC);
    }

    private boolean finish(Claim claim, EventFacts facts, String status, Reason reason, String error) {
        return database.sql("""
                        UPDATE payments.provider_event
                        SET status = ?, reason_code = ?, last_error = coalesce(?, last_error), finished_at = now(),
                            event_type = ?, provider_payment_id = ?, reported_amount_minor = ?, reported_currency = ?,
                            occurred_at = ?
                        WHERE id = ? AND status = 'RECEIVED' AND attempts = ?""")
                        .params(
                                status,
                                reason == null ? null : reason.name(),
                                error,
                                facts.type(),
                                facts.paymentId(),
                                facts.amountMinor(),
                                facts.currency(),
                                utc(facts.occurredAt()),
                                claim.id(),
                                claim.attempts())
                        .update()
                == 1;
    }

    /**
     * Lets a quarantined event be tried again. The limit goes up and {@code attempts} stays, so that a report from an
     * attempt before the requeue is still recognised as outdated.
     *
     * @return false if the event does not exist or is not quarantined
     */
    boolean requeue(UUID id) {
        return database.sql("""
                        UPDATE payments.provider_event
                        SET status = 'RECEIVED', reason_code = NULL, finished_at = NULL, next_attempt_at = now(),
                            attempt_limit = attempts + 10
                        WHERE id = ? AND status = 'QUARANTINED'""").param(id).update() == 1;
    }

    /** A quarantined event that an operator decides about. */
    record Quarantined(String provider, String reasonCode, EventFacts facts, UUID correlationId) {}

    /**
     * Locks the event until the end of the transaction. Of two decisions at once, the second one finds nothing.
     *
     * @return nothing if the event does not exist or is not quarantined
     */
    Optional<Quarantined> lockQuarantined(UUID id) {
        return database.sql("""
                        SELECT provider, reason_code, event_type, provider_payment_id, reported_amount_minor,
                               reported_currency, occurred_at, correlation_id
                        FROM payments.provider_event WHERE id = ? AND status = 'QUARANTINED' FOR UPDATE""")
                .param(id)
                .query((row, number) -> new Quarantined(
                        row.getString("provider"),
                        row.getString("reason_code"),
                        new EventFacts(
                                row.getString("event_type"),
                                row.getString("provider_payment_id"),
                                row.getObject("reported_amount_minor", Long.class),
                                row.getString("reported_currency"),
                                instant(row.getObject("occurred_at", OffsetDateTime.class))),
                        row.getObject("correlation_id", UUID.class)))
                .optional();
    }

    /** The caller holds the lock from {@link #lockQuarantined}. */
    void markAccepted(UUID id) {
        database.sql("""
                        UPDATE payments.provider_event
                        SET status = 'PROCESSED', reason_code = NULL, finished_at = now()
                        WHERE id = ?""").param(id).update();
    }

    /**
     * Keeps the reason and the time of the quarantine. When it was closed, and why, is in the audit log. The caller holds
     * the lock from {@link #lockQuarantined}.
     */
    void markClosed(UUID id) {
        var closed = database.sql(
                        "UPDATE payments.provider_event SET status = 'CLOSED' WHERE id = ? AND status = 'QUARANTINED'")
                .param(id)
                .update();
        if (closed != 1) {
            throw new IllegalStateException("Event " + id + " is not quarantined. The caller must hold its lock.");
        }
    }

    private static Instant instant(OffsetDateTime time) {
        return time == null ? null : time.toInstant();
    }

    boolean exists(UUID id) {
        return database.sql("SELECT count(*) FROM payments.provider_event WHERE id = ?")
                        .param(id)
                        .query(Long.class)
                        .single()
                == 1;
    }
}
