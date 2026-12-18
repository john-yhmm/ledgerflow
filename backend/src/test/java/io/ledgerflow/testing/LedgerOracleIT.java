package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.Connection;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** The checker must be able to fail. Each test corrupts the ledger in one way, inside a transaction that is undone. */
class LedgerOracleIT extends DatabaseTest {

    private static final String ENTRY = "00000000-0000-0000-0000-000000000001";
    private static final String PAYMENT = "00000000-0000-0000-0000-000000000002";

    private Connection superuser;

    @BeforeEach
    void storeOneCorrectCapture() throws SQLException {
        superuser = TestDatabase.connect(Role.SUPERUSER);
        superuser.createStatement().execute("SET session_replication_role = replica");
        superuser.setAutoCommit(false);
        run("""
                INSERT INTO ledger.journal_entry
                    (id, posting_type, source_id, currency, total_minor, effective_at, accounting_date, correlation_id)
                VALUES ('%s', 'PAYMENT_CAPTURE', '%s', 'THB', 100000, '2026-12-01T10:00+07', '2026-12-01',
                        gen_random_uuid())""".formatted(ENTRY, PAYMENT));
        run("""
                INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                VALUES ('%1$s', 1, '1100', 'D', 100000, '%2$s'), ('%1$s', 2, '2100', 'C', 100000, '%2$s')""".formatted(ENTRY, PAYMENT));
    }

    @AfterEach
    void undo() throws SQLException {
        superuser.rollback();
        superuser.close();
    }

    @Test
    void accepts_a_correct_ledger() {
        assertThatCode(() -> LedgerOracle.check(superuser, 100_000)).doesNotThrowAnyException();
    }

    @Test
    void notices_a_missing_line() throws SQLException {
        run("DELETE FROM ledger.journal_line WHERE side = 'C'");
        assertRejected("unbalanced journal entries");
    }

    @Test
    void notices_lines_that_agree_with_each_other_but_not_with_the_total() throws SQLException {
        run("UPDATE ledger.journal_line SET amount_minor = 1");
        assertRejected("unbalanced journal entries");
    }

    @Test
    void notices_swapped_accounts() throws SQLException {
        run("UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END");
        assertRejected("capture entries that are not 1100 debit, 2100 credit");
    }

    @Test
    void notices_a_line_for_another_payment() throws SQLException {
        run("UPDATE ledger.journal_line SET payment_id = gen_random_uuid() WHERE side = 'D'");
        assertRejected("capture entries that are not 1100 debit, 2100 credit");
    }

    @Test
    void notices_a_balanced_entry_with_the_wrong_amount() throws SQLException {
        run("UPDATE ledger.journal_line SET amount_minor = 1000");
        run("UPDATE ledger.journal_entry SET total_minor = 1000");
        assertRejected("captured amounts in the journal");
    }

    @Test
    void notices_that_nothing_was_posted() throws SQLException {
        run("DELETE FROM ledger.journal_line");
        run("DELETE FROM ledger.journal_entry");
        assertRejected("captured amounts in the journal");
    }

    @Test
    void notices_money_on_an_account_outside_capture_entries() throws SQLException {
        run("ALTER TABLE ledger.journal_entry DROP CONSTRAINT journal_entry_posting_type_known");
        run("UPDATE ledger.journal_entry SET posting_type = 'OTHER'");
        assertThatThrownBy(() -> LedgerOracle.check(superuser)).hasMessageContaining("account balances");
    }

    @Test
    void accepts_a_wrong_entry_that_was_reversed_and_posted_again() throws SQLException {
        correctTheCapture();
        assertThatCode(() -> LedgerOracle.check(superuser, 100_000)).doesNotThrowAnyException();
        assertThatCode(() -> LedgerOracle.checkCorrections(superuser, 1)).doesNotThrowAnyException();
    }

    @Test
    void notices_a_correction_that_the_test_did_not_declare() throws SQLException {
        correctTheCapture();
        assertThatThrownBy(() -> LedgerOracle.checkCorrections(superuser, 0)).hasMessageContaining("reversals");
    }

    @Test
    void notices_a_reversal_without_a_new_entry() throws SQLException {
        correctTheCapture();
        run(
                "DELETE FROM ledger.journal_line WHERE entry_id IN (SELECT id FROM ledger.journal_entry WHERE revision = 3)");
        run("DELETE FROM ledger.journal_entry WHERE revision = 3");
        assertRejected("captured amounts in the journal");
    }

    @Test
    void notices_a_new_entry_without_a_reversal() throws SQLException {
        correctTheCapture();
        run(
                "DELETE FROM ledger.journal_line WHERE entry_id IN (SELECT id FROM ledger.journal_entry WHERE revision = 2)");
        run("DELETE FROM ledger.journal_entry WHERE revision = 2");
        assertRejected("numbered 1, 2, 3");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END",
                "UPDATE ledger.journal_line SET payment_id = gen_random_uuid()",
                "UPDATE ledger.journal_line SET account_code = '1100'"
            })
    void notices_a_reversal_that_is_no_mirror(String damage) throws SQLException {
        correctTheCapture();
        run(damage + " WHERE entry_id IN (SELECT id FROM ledger.journal_entry WHERE revision = 2)");
        assertRejected("do not cancel out");
    }

    /** Debit and credit of the first entry are swapped, then reversed, then posted correctly. */
    private void correctTheCapture() throws SQLException {
        run("UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END");
        for (var revision : new int[] {2, 3}) {
            run("""
                    WITH entry AS (
                        INSERT INTO ledger.journal_entry (id, posting_type, source_id, currency, total_minor, effective_at,
                                                          accounting_date, correlation_id, revision)
                        VALUES (gen_random_uuid(), 'PAYMENT_CAPTURE', '%s', 'THB', 100000, '2026-12-01T10:00+07',
                                (now() AT TIME ZONE 'Asia/Bangkok')::date, gen_random_uuid(), %d)
                        RETURNING id, source_id)
                    INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                    SELECT id, 1, '1100', 'D', 100000, source_id FROM entry
                    UNION ALL SELECT id, 2, '2100', 'C', 100000, source_id FROM entry""".formatted(PAYMENT, revision));
        }
    }

    @Test
    void accepts_money_in_suspense() throws SQLException {
        storeSuspense();
        assertThatCode(() -> LedgerOracle.check(superuser, new long[] {100_000}, new long[] {90_000}))
                .doesNotThrowAnyException();
        assertThatCode(() -> LedgerOracle.checkSuspense(superuser)).doesNotThrowAnyException();
    }

    @Test
    void notices_money_in_suspense_that_the_test_did_not_declare() throws SQLException {
        storeSuspense();
        assertRejected("amounts in suspense");
    }

    @Test
    void notices_a_suspense_entry_that_names_a_payment() throws SQLException {
        storeSuspense();
        run("UPDATE ledger.journal_line SET payment_id = gen_random_uuid() WHERE account_code = '2900'");
        assertThatThrownBy(() -> LedgerOracle.check(superuser, new long[] {100_000}, new long[] {90_000}))
                .hasMessageContaining("1100 debit, 2900 credit");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE payments.unmatched_capture SET released_at = now()",
                "UPDATE payments.unmatched_capture SET amount_minor = 1",
                "DELETE FROM payments.unmatched_capture",
                "DELETE FROM ledger.journal_entry WHERE posting_type = 'UNMATCHED_CAPTURE'"
            })
    void notices_when_payments_and_ledger_disagree_about_suspense(String damage) throws SQLException {
        storeSuspense();
        run(damage);
        assertThatThrownBy(() -> LedgerOracle.checkSuspense(superuser)).hasMessageContaining("unmatched captures");
    }

    @Test
    void notices_a_release_that_the_test_did_not_declare() throws SQLException {
        correctTheCapture();
        run("UPDATE ledger.journal_entry SET posting_type = 'UNMATCHED_CAPTURE'");
        assertThatThrownBy(() -> LedgerOracle.checkReleases(superuser, 0)).hasMessageContaining("releases");
    }

    /** The capture came from suspense, so it counts on the day of the release and not on its own. */
    @ParameterizedTest
    @CsvSource({"2026-12-05, true", "2026-12-01, false", "2026-12-06, false"})
    void a_capture_from_suspense_counts_on_the_day_of_its_release(String day, boolean accepted) throws SQLException {
        storePaymentAndEvent();
        run("UPDATE ledger.journal_entry SET accounting_date = '%s'".formatted(day));
        run("""
                INSERT INTO ledger.journal_entry (id, posting_type, source_id, currency, total_minor, effective_at,
                                                  accounting_date, correlation_id, posted_at, revision)
                SELECT gen_random_uuid(), 'UNMATCHED_CAPTURE', gen_random_uuid(), 'THB', 100000, effective_at,
                       '2026-12-05', correlation_id, '2026-12-05T10:00+07', 2
                FROM ledger.journal_entry""");

        if (accepted) {
            assertThatCode(() -> LedgerOracle.checkPayments(superuser)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> LedgerOracle.checkPayments(superuser))
                    .hasMessageContaining("payments that are not");
        }
    }

    /** Only the event changes, so payments and ledger still agree with each other. */
    @ParameterizedTest
    @ValueSource(
            strings = {"status = 'CLOSED'", "status = 'PROCESSED'", "reported_amount_minor = 1", "event_type = 'x'"})
    void notices_money_in_suspense_that_no_open_event_asks_about(String change) throws SQLException {
        storeSuspense();
        run("UPDATE payments.provider_event SET " + change);
        assertThatThrownBy(() -> LedgerOracle.checkSuspense(superuser)).hasMessageContaining("without an open event");
    }

    @ParameterizedTest
    @CsvSource({
        "CLOSED, PROVIDER_EVENT_CLOSED, 90000, true",
        "CLOSED, PROVIDER_EVENT_REQUEUED, 90000, false",
        "IGNORED, PROVIDER_EVENT_CLOSED, 90000, false",
        "CLOSED, PROVIDER_EVENT_CLOSED, 1, false"
    })
    void money_leaves_suspense_only_for_a_reason(String status, String action, long reported, boolean accepted)
            throws SQLException {
        storeSuspense();
        run("DELETE FROM ledger.journal_entry WHERE posting_type = 'UNMATCHED_CAPTURE'");
        run("UPDATE payments.provider_event SET reported_amount_minor = " + reported);
        run("UPDATE payments.unmatched_capture SET released_at = now()");
        run("UPDATE payments.provider_event SET status = '%s'".formatted(status));
        run("""
                INSERT INTO audit.operator_action (operator, action, subject_id, reason)
                SELECT 'operator', '%s', id, 'x' FROM payments.provider_event""".formatted(action));

        if (accepted) {
            assertThatCode(() -> LedgerOracle.checkSuspense(superuser)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> LedgerOracle.checkSuspense(superuser)).hasMessageContaining("money that left");
        }
    }

    /** Its money was in suspense and was closed before the payment was captured. It counts on the day it was posted. */
    @ParameterizedTest
    @CsvSource({"2026-12-05, true", "2026-12-06, true", "2026-12-01, false", "2026-12-04, false", "2026-12-07, false"})
    void a_capture_whose_money_was_closed_counts_on_the_day_it_is_posted(String day, boolean accepted)
            throws SQLException {
        storePaymentAndEvent();
        run("""
                INSERT INTO payments.unmatched_capture
                    (id, provider, provider_payment_id, occurred_at, amount_minor, currency, released_at)
                VALUES (gen_random_uuid(), 'simpay', 'pay_1', '2026-12-01T10:00+07', 100000, 'THB', now())""");
        run("UPDATE ledger.journal_entry SET posted_at = '2026-12-05T10:00+07', accounting_date = '%s'".formatted(day));

        if (accepted) {
            assertThatCode(() -> LedgerOracle.checkPayments(superuser)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> LedgerOracle.checkPayments(superuser))
                    .hasMessageContaining("payments that are not");
        }
    }

    @Test
    void money_in_suspense_may_wait_for_an_event_that_is_tried_again() throws SQLException {
        storeSuspense();
        run("UPDATE payments.provider_event SET status = 'RECEIVED', reason_code = NULL, finished_at = NULL");
        assertThatCode(() -> LedgerOracle.checkSuspense(superuser)).doesNotThrowAnyException();
    }

    /** The money of a captured payment left suspense with the capture. Another closed event explains nothing. */
    @ParameterizedTest
    @CsvSource({"pay_2, 90000, true", "pay_2, 1, false", "pay_3, 90000, false"})
    void money_leaves_suspense_with_its_own_payment(String payment, long amount, boolean accepted) throws SQLException {
        storeSuspense();
        run("DELETE FROM ledger.journal_entry WHERE posting_type = 'UNMATCHED_CAPTURE'");
        run("UPDATE payments.unmatched_capture SET released_at = now()");
        run("UPDATE payments.provider_event SET status = 'PROCESSED', reason_code = NULL");
        run("""
                INSERT INTO payments.payment
                    (id, provider, provider_payment_id, order_reference, amount_minor, currency, status, version,
                     captured_at, captured_amount_minor)
                VALUES (gen_random_uuid(), 'simpay', '%s', 'order-2', %d, 'THB', 'CAPTURED', 1, '2026-12-01T10:00+07',
                        %d)""".formatted(payment, amount, amount));

        if (accepted) {
            assertThatCode(() -> LedgerOracle.checkSuspense(superuser)).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(() -> LedgerOracle.checkSuspense(superuser)).hasMessageContaining("money that left");
        }
    }

    private void storeSuspense() throws SQLException {
        run("""
                INSERT INTO payments.provider_event
                    (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id, status, reason_code,
                     finished_at, event_type, provider_payment_id, reported_amount_minor, reported_currency, occurred_at)
                VALUES (gen_random_uuid(), 'simpay', 'msg_1', '', now(), '', '', gen_random_uuid(), 'QUARANTINED',
                        'ATTEMPTS_EXHAUSTED', now(), 'payment.captured', 'pay_2', 90000, 'THB', '2026-12-01T10:00+07')""");
        run("""
                INSERT INTO payments.unmatched_capture
                    (id, provider, provider_payment_id, occurred_at, amount_minor, currency)
                VALUES ('00000000-0000-0000-0000-000000000003', 'simpay', 'pay_2', '2026-12-01T10:00+07', 90000,
                        'THB')""");
        run("""
                WITH entry AS (
                    INSERT INTO ledger.journal_entry (id, posting_type, source_id, currency, total_minor, effective_at,
                                                      accounting_date, correlation_id)
                    VALUES (gen_random_uuid(), 'UNMATCHED_CAPTURE', '00000000-0000-0000-0000-000000000003', 'THB', 90000,
                            '2026-12-01T10:00+07', '2026-12-01', gen_random_uuid())
                    RETURNING id)
                INSERT INTO ledger.journal_line (entry_id, line_no, account_code, side, amount_minor, payment_id)
                SELECT id, 1, '1100', 'D', 90000, NULL::uuid FROM entry
                UNION ALL SELECT id, 2, '2900', 'C', 90000, NULL FROM entry""");
    }

    @Test
    void accepts_a_corrected_payment_whose_new_entry_counts_on_a_later_day() throws SQLException {
        storePaymentAndEvent();
        correctTheCapture();
        assertThatCode(() -> LedgerOracle.checkPayments(superuser)).doesNotThrowAnyException();
    }

    @Test
    void accepts_a_captured_payment_with_its_entry_and_event() throws SQLException {
        storePaymentAndEvent();
        assertThatCode(() -> LedgerOracle.checkPayments(superuser)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE payments.payment SET status = 'PENDING', captured_at = NULL, captured_amount_minor = NULL",
                "UPDATE payments.payment SET captured_at = captured_at + interval '1 second'",
                "UPDATE ledger.journal_entry SET accounting_date = '2026-12-02'",
                // Captured with an amount that nobody registered and nobody accepted.
                "UPDATE payments.payment SET amount_minor = 1",
                "UPDATE payments.payment SET captured_amount_minor = 1",
                "UPDATE payments.payment SET version = 2",
                "DELETE FROM payments.payment",
                "DELETE FROM ledger.journal_entry",
                "DELETE FROM messaging.outbox_event",
                "UPDATE messaging.outbox_event SET payload = replace(payload, '100000', '1')",
                "UPDATE messaging.outbox_event SET payload = replace(payload, 'amountMinor', 'amount')",
                """
                ALTER TABLE messaging.outbox_event DROP CONSTRAINT outbox_event_one_per_subject;
                INSERT INTO messaging.outbox_event (id, type, subject_id, payload, correlation_id)
                SELECT gen_random_uuid(), type, subject_id, payload, correlation_id FROM messaging.outbox_event"""
            })
    void notices_when_payment_entry_and_event_disagree(String damage) throws SQLException {
        storePaymentAndEvent();
        run(damage);
        assertThatThrownBy(() -> LedgerOracle.checkPayments(superuser)).hasMessageContaining("payments that are not");
    }

    private void storePaymentAndEvent() throws SQLException {
        run("""
                INSERT INTO payments.payment
                    (id, provider, provider_payment_id, order_reference, amount_minor, currency, status, version,
                     captured_at, captured_amount_minor)
                VALUES ('%s', 'simpay', 'pay_1', 'order-1', 100000, 'THB', 'CAPTURED', 1, '2026-12-01T10:00+07', 100000)""".formatted(PAYMENT));
        run("""
                INSERT INTO messaging.outbox_event (id, type, subject_id, payload, correlation_id)
                VALUES (gen_random_uuid(), 'payment.captured', '%s',
                        '{"timestamp": "2026-12-01T03:00:00Z", "data": {"amountMinor": 100000, "paymentVersion": 1}}',
                        gen_random_uuid())""".formatted(PAYMENT));
    }

    private void assertRejected(String reason) {
        assertThatThrownBy(() -> LedgerOracle.check(superuser, 100_000))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(reason);
    }

    private void run(String sql) throws SQLException {
        try (var command = superuser.createStatement()) {
            command.execute(sql);
        }
    }
}
