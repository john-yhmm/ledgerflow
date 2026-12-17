package io.ledgerflow.shared;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class BackoffTest {

    @Test
    void the_wait_doubles_until_it_reaches_the_longest_wait() {
        var backoff = new Backoff(Duration.ofSeconds(5), Duration.ofMinutes(10));

        assertThat(IntStream.rangeClosed(1, 10).mapToObj(backoff::afterAttempt).map(Duration::toSeconds))
                .containsExactly(5L, 10L, 20L, 40L, 80L, 160L, 320L, 600L, 600L, 600L);
    }

    @Test
    void a_very_high_attempt_number_does_not_overflow() {
        var backoff = new Backoff(Duration.ofSeconds(5), Duration.ofHours(1));

        assertThat(backoff.afterAttempt(Integer.MAX_VALUE)).isEqualTo(Duration.ofHours(1));
    }
}
