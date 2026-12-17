package io.ledgerflow.shared;

import java.time.Duration;

/** Waits between attempts: the first one, then twice as long each time, up to the longest. */
public record Backoff(Duration first, Duration longest) {

    public Duration afterAttempt(int attempt) {
        // 2^30 times any first wait is beyond every longest wait, and cannot overflow.
        var wait = first.multipliedBy(1L << Math.min(attempt - 1, 30));
        return wait.compareTo(longest) < 0 ? wait : longest;
    }
}
