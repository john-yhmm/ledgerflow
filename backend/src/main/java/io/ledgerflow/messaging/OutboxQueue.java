package io.ledgerflow.messaging;

import io.ledgerflow.shared.Backoff;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The delivery state of outbox events. Claims work as in the inbox: the attempt is counted and committed before the
 * work. Each method is one statement.
 */
@Component
class OutboxQueue {

    /** More than connecting and answering can take together: twice the longest allowed timeout. */
    private static final Duration CLAIM = Duration.ofSeconds(90);

    private static final Backoff RETRIES = new Backoff(Duration.ofSeconds(5), Duration.ofHours(1));
    private static final int LONGEST_LIST = 100;

    record Claim(UUID id, int attempts, int attemptLimit, String payload, UUID correlationId) {

        boolean isLast() {
            return attempts >= attemptLimit;
        }

        boolean isBeyondLimit() {
            return attempts > attemptLimit;
        }
    }

    record DeadEvent(UUID id, String type, UUID subjectId, int attempts, String lastError, Instant createdAt) {}

    private final JdbcClient database;

    OutboxQueue(JdbcClient database) {
        this.database = database;
    }

    Optional<Claim> claimNext() {
        return database.sql("""
                        UPDATE messaging.outbox_event
                        SET attempts = attempts + 1, next_attempt_at = now() + make_interval(secs => ?)
                        WHERE id = (
                            SELECT id FROM messaging.outbox_event
                            WHERE status = 'PENDING' AND next_attempt_at <= now()
                            ORDER BY next_attempt_at
                            LIMIT 1
                            FOR UPDATE SKIP LOCKED)
                        RETURNING id, attempts, attempt_limit, payload, correlation_id""").param(CLAIM.toSeconds()).query(Claim.class).optional();
    }

    /**
     * Does not ask which attempt it was, or whether another one gave up in the meantime: the merchant has the
     * notification.
     */
    void markPublished(Claim claim) {
        database.sql("""
                        UPDATE messaging.outbox_event SET status = 'PUBLISHED', finished_at = now()
                        WHERE id = ? AND status IN ('PENDING', 'DEAD')""").param(claim.id()).update();
    }

    /**
     * Plans the next attempt, or gives up after the last one. Does nothing if the event was finished or claimed again in
     * the meantime.
     *
     * @return whether the report was still current
     */
    boolean recordFailure(Claim claim, String error) {
        if (claim.isLast()) {
            return giveUp(claim, error);
        }
        return database.sql("""
                        UPDATE messaging.outbox_event
                        SET next_attempt_at = now() + make_interval(secs => ?), last_error = ?
                        WHERE id = ? AND status = 'PENDING' AND attempts = ?""")
                        .params(RETRIES.afterAttempt(claim.attempts()).toSeconds(), error, claim.id(), claim.attempts())
                        .update()
                == 1;
    }

    /** @param error null to keep the last known one */
    boolean giveUp(Claim claim, String error) {
        return database.sql("""
                        UPDATE messaging.outbox_event
                        SET status = 'DEAD', finished_at = now(), last_error = coalesce(?, last_error)
                        WHERE id = ? AND status = 'PENDING' AND attempts = ?""").params(error, claim.id(), claim.attempts()).update() == 1;
    }

    /** @return false if the event does not exist or is not dead */
    boolean requeue(UUID id) {
        return database.sql("""
                        UPDATE messaging.outbox_event
                        SET status = 'PENDING', finished_at = NULL, next_attempt_at = now(),
                            attempt_limit = attempts + 15
                        WHERE id = ? AND status = 'DEAD'""").param(id).update() == 1;
    }

    boolean exists(UUID id) {
        return database.sql("SELECT count(*) FROM messaging.outbox_event WHERE id = ?")
                        .param(id)
                        .query(Long.class)
                        .single()
                == 1;
    }

    long countDead() {
        return database.sql("SELECT count(*) FROM messaging.outbox_event WHERE status = 'DEAD'")
                .query(Long.class)
                .single();
    }

    /** At most 100, the oldest first. */
    List<DeadEvent> dead(int offset) {
        return database.sql("""
                        SELECT id, type, subject_id, attempts, last_error, created_at
                        FROM messaging.outbox_event WHERE status = 'DEAD'
                        ORDER BY created_at, id LIMIT ? OFFSET ?""")
                .params(LONGEST_LIST, offset)
                .query(DeadEvent.class)
                .list();
    }
}
