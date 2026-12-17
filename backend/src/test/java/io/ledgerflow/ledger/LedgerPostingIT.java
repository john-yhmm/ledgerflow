package io.ledgerflow.ledger;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.UNIQUE_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

class LedgerPostingIT extends DatabaseTest {

    private static final Instant CAPTURED_AT = Instant.parse("2026-01-31T20:00:00Z");

    @Autowired
    Ledger ledger;

    @Autowired
    Journal journal;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    JdbcClient database;

    @Test
    void a_capture_is_stored_as_one_balanced_entry() {
        var capture = capture(100_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture));

        var entry = database.sql("SELECT *, effective_at AT TIME ZONE 'UTC' AS effective_utc FROM ledger.journal_entry")
                .query()
                .singleRow();
        assertThat(entry)
                .containsEntry("posting_type", "PAYMENT_CAPTURE")
                .containsEntry("source_id", capture.paymentId())
                .containsEntry("currency", "THB")
                .containsEntry("total_minor", 100_000L)
                .containsEntry("correlation_id", capture.correlationId());
        assertThat(entry.get("effective_utc")).hasToString("2026-01-31 20:00:00.0");
        assertThat(entry.get("accounting_date")).hasToString("2026-02-01");
        assertThat(database.sql("SELECT account_code || side || amount_minor FROM ledger.journal_line ORDER BY line_no")
                        .query(String.class)
                        .list())
                .containsExactly("1100D100000", "2100C100000");
        expectCapturesWithoutPayments(100_000);
    }

    @Test
    void the_database_sets_the_posting_time() {
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture(100_000)));

        assertThat(database.sql("SELECT now() - posted_at < interval '1 minute' FROM ledger.journal_entry")
                        .query(Boolean.class)
                        .single())
                .isTrue();
        expectCapturesWithoutPayments(100_000);
    }

    @Test
    void posting_without_a_transaction_is_refused() {
        assertThatExceptionOfType(IllegalTransactionStateException.class)
                .isThrownBy(() -> ledger.postPaymentCapture(capture(100_000)));
    }

    @Test
    void a_rollback_by_the_caller_removes_the_entry() {
        transaction.executeWithoutResult(status -> {
            ledger.postPaymentCapture(capture(100_000));
            status.setRollbackOnly();
        });
        // The check after each test expects an empty ledger.
    }

    @Test
    void several_captures_can_be_posted_in_one_transaction() {
        transaction.executeWithoutResult(status -> {
            ledger.postPaymentCapture(capture(100_000));
            ledger.postPaymentCapture(capture(2_550));
        });
        expectCapturesWithoutPayments(100_000, 2_550);
    }

    @Test
    void an_unbalanced_entry_fails_inside_the_posting_call_and_not_only_at_commit() {
        var good = JournalEntry.of(capture(100_000));
        var bad = new JournalEntry(
                good.id(),
                good.postingType(),
                good.sourceId(),
                good.revision(),
                good.total(),
                good.effectiveAt(),
                good.accountingDate(),
                good.correlationId(),
                List.of(good.lines().getFirst()));
        var returned = new AtomicBoolean();

        var rejection = Rejection.of(() -> transaction.executeWithoutResult(status -> {
            journal.append(bad);
            returned.set(true);
        }));

        assertThat(rejection).isEqualTo(new Rejection(CHECK_VIOLATION, "journal_entry_balanced"));
        assertThat(returned).isFalse();
    }

    @Test
    void a_second_capture_posting_for_a_payment_is_rejected() {
        var capture = capture(100_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture));

        assertThat(Rejection.of(() -> transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture))))
                .isEqualTo(new Rejection(UNIQUE_VIOLATION, "journal_entry_one_per_fact"));
        expectCapturesWithoutPayments(100_000);
    }

    @Test
    void of_two_simultaneous_postings_for_a_payment_only_the_first_is_kept() throws Exception {
        var capture = capture(100_000);
        var second = new CompletableFuture<Void>();

        transaction.executeWithoutResult(status -> {
            ledger.postPaymentCapture(capture);
            // The first posting is not committed yet, so the second cannot see it. It has to wait for the outcome.
            second.completeAsync(() -> {
                transaction.executeWithoutResult(other -> ledger.postPaymentCapture(capture));
                return null;
            });
            LockWaits.awaitOneBlockedSession();
        });

        assertThatThrownBy(second::join)
                .isInstanceOf(CompletionException.class)
                .satisfies(failure -> assertThat(Rejection.from(failure))
                        .isEqualTo(new Rejection(UNIQUE_VIOLATION, "journal_entry_one_per_fact")));
        expectCapturesWithoutPayments(100_000);
    }

    @Test
    void if_the_first_of_two_simultaneous_postings_is_rolled_back_the_second_is_kept() throws Exception {
        var capture = capture(100_000);
        var second = new CompletableFuture<Void>();

        transaction.executeWithoutResult(status -> {
            ledger.postPaymentCapture(capture);
            second.completeAsync(() -> {
                transaction.executeWithoutResult(other -> ledger.postPaymentCapture(capture));
                return null;
            });
            LockWaits.awaitOneBlockedSession();
            status.setRollbackOnly();
        });

        assertThat(second).succeedsWithin(Duration.ofSeconds(5));
        expectCapturesWithoutPayments(100_000);
    }

    @Test
    void a_reversal_that_is_no_mirror_fails_inside_the_posting_call_and_not_only_at_commit() {
        var capture = capture(100_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture));
        var again = JournalEntry.of(capture);
        var bad = new JournalEntry(
                again.id(),
                again.postingType(),
                again.sourceId(),
                2,
                again.total(),
                again.effectiveAt(),
                LocalDate.parse("2099-01-01"),
                again.correlationId(),
                again.lines());
        var returned = new AtomicBoolean();

        var rejection = Rejection.of(() -> transaction.executeWithoutResult(status -> {
            journal.append(bad);
            returned.set(true);
        }));

        assertThat(rejection).isEqualTo(new Rejection(CHECK_VIOLATION, "journal_entry_reversal_is_mirror"));
        assertThat(returned).isFalse();
        expectCapturesWithoutPayments(100_000);
    }

    /** The clock is far in the future, because PostgreSQL refuses a correction that counts on a past day. */
    @Test
    void a_correction_counts_on_the_day_it_is_made_and_keeps_the_time_of_the_capture() {
        var newYearInBangkok = Instant.parse("2098-12-31T17:00:00Z");
        var ledgerOfTheFuture = new Ledger(journal, Clock.fixed(newYearInBangkok, ZoneOffset.UTC));
        var posted = capture(1_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(posted));

        transaction.executeWithoutResult(status -> ledgerOfTheFuture.correctPaymentCapture(
                new PaymentCapture(posted.paymentId(), Money.thb(100_000), CAPTURED_AT, UUID.randomUUID())));

        assertThat(database.sql("""
                                SELECT revision || ' ' || accounting_date || ' ' || (effective_at AT TIME ZONE 'UTC')
                                FROM ledger.journal_entry ORDER BY revision""").query(String.class).list())
                .containsExactly(
                        "1 2026-02-01 2026-01-31 20:00:00",
                        "2 2099-01-01 2098-12-31 17:00:00",
                        "3 2099-01-01 2026-01-31 20:00:00");
        expectCapturesWithoutPayments(100_000);
        expectCorrections(1);
    }

    /** If the clock were read twice, the money would be on neither account or on both for a day, once in a while. */
    @Test
    void a_release_counts_on_one_day_even_at_midnight() {
        var lastMoment = Instant.parse("2098-12-31T16:59:59.999Z");
        var readings = new AtomicInteger();
        var clock = new Clock() {
            @Override
            public Instant instant() {
                return lastMoment.plusSeconds(readings.getAndIncrement());
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        var unmatched = new UnmatchedCapture(UUID.randomUUID(), Money.thb(100_000), CAPTURED_AT, UUID.randomUUID());
        var other = new UnmatchedCapture(UUID.randomUUID(), Money.thb(100_000), CAPTURED_AT, UUID.randomUUID());
        transaction.executeWithoutResult(status -> {
            ledger.postUnmatchedCapture(unmatched);
            ledger.postUnmatchedCapture(other);
        });

        transaction.executeWithoutResult(status -> new Ledger(journal, clock)
                .postCaptureFromSuspense(capture(100_000), List.of(unmatched.id(), other.id())));

        assertThat(database.sql("SELECT DISTINCT accounting_date::text FROM ledger.journal_entry ORDER BY 1")
                        .query(String.class)
                        .list())
                .containsExactly("2026-02-01", "2098-12-31");
        expectCapturesWithoutPayments(100_000);
        expectReleases(2);
    }

    /** Callers hold a lock on the payment. If one forgets to, the unique key still allows only one correction. */
    @Test
    void of_two_simultaneous_corrections_without_a_lock_only_the_first_is_kept() throws Exception {
        var posted = capture(1_000);
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(posted));
        var correct = new PaymentCapture(posted.paymentId(), Money.thb(100_000), CAPTURED_AT, UUID.randomUUID());
        var second = new CompletableFuture<Void>();

        transaction.executeWithoutResult(status -> {
            assertThat(ledger.correctPaymentCapture(correct)).isPresent();
            second.completeAsync(() -> {
                transaction.executeWithoutResult(other -> ledger.correctPaymentCapture(correct));
                return null;
            });
            LockWaits.awaitOneBlockedSession();
        });

        assertThatThrownBy(second::join)
                .isInstanceOf(CompletionException.class)
                .satisfies(failure -> assertThat(Rejection.from(failure))
                        .isEqualTo(new Rejection(UNIQUE_VIOLATION, "journal_entry_one_per_fact")));
        expectCapturesWithoutPayments(100_000);
        expectCorrections(1);
    }

    @Test
    void correcting_without_a_transaction_is_refused() {
        assertThatExceptionOfType(IllegalTransactionStateException.class)
                .isThrownBy(() -> ledger.correctPaymentCapture(capture(100_000)));
    }

    /** The application always posts both entries together. Something else must have written this history. */
    @Test
    void a_capture_without_a_current_entry_is_not_corrected() throws Exception {
        var capture = capture(100_000);
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> ledger.correctPaymentCapture(capture)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no current entry");

        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(capture));
        try (var connection = TestDatabase.connect(Role.APP)) {
            connection.setAutoCommit(false);
            new JournalRows(connection).reversal(100_000, capture.paymentId(), 2);
            connection.commit();
        }
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> ledger.correctPaymentCapture(capture)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no current entry");
        expectCapturesWithoutPayments();
        expectCorrections(1);
    }

    private static PaymentCapture capture(long satang) {
        return new PaymentCapture(UUID.randomUUID(), Money.thb(satang), CAPTURED_AT, UUID.randomUUID());
    }
}
