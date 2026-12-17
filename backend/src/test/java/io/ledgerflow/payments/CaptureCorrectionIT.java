package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The entries here are damaged by a superuser with the triggers switched off. That stands for a release that posted to
 * the wrong accounts: the entry is wrong, the payment is right, and the application has to repair it by itself.
 */
class CaptureCorrectionIT extends DatabaseTest {

    private static final String SWAP_SIDES =
            "UPDATE ledger.journal_line SET side = CASE side WHEN 'D' THEN 'C' ELSE 'D' END";
    private static final String REASON = "{\"reason\": \"release 12 swapped the accounts\"}";

    @Autowired
    InboxWorker worker;

    @Autowired
    Inbox inbox;

    @Autowired
    EventProcessor processor;

    @Autowired
    TransactionTemplate transaction;

    @Autowired
    CaptureCorrection correction;

    @Autowired
    JdbcClient database;

    @Test
    void a_wrong_entry_is_reversed_and_posted_again() {
        var payment = capturedPayment();
        damage(SWAP_SIDES);

        correct(payment, REASON).expectStatus().isNoContent();

        assertThat(database.sql("""
                                SELECT e.revision || ' ' || string_agg(l.side || l.account_code || ' ' || l.amount_minor, ', '
                                                                       ORDER BY l.side DESC)
                                FROM ledger.journal_entry e JOIN ledger.journal_line l ON l.entry_id = e.id
                                GROUP BY e.id ORDER BY e.revision""").query(String.class).list())
                .containsExactly(
                        "1 D2100 100000, C1100 100000", "2 D1100 100000, C2100 100000", "3 D1100 100000, C2100 100000");
        expectCaptures(100_000);
        expectCorrections(1);
    }

    /** The check after each test compares the new entry with the payment. */
    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE ledger.journal_line SET account_code = '1100'",
                "UPDATE ledger.journal_line SET amount_minor = 1000; UPDATE ledger.journal_entry SET total_minor = 1000",
                "UPDATE ledger.journal_line SET payment_id = '00000000-0000-0000-0000-000000000009'",
                "UPDATE ledger.journal_entry SET effective_at = effective_at - interval '1 second'"
            })
    void a_wrong_account_amount_payment_or_time_is_corrected(String mistake) {
        var payment = capturedPayment();
        damage(mistake);

        correct(payment, REASON).expectStatus().isNoContent();

        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void a_correct_entry_is_left_alone() {
        var payment = capturedPayment();

        expectProblem(correct(payment, REASON), HttpStatus.CONFLICT, "ENTRY_ALREADY_CORRECT");

        assertThat(corrections()).isEmpty();
        expectCaptures(100_000);
    }

    /** Known limitation: a correction counts today, so it could not put the entry on the right day either. */
    @Test
    void a_wrong_accounting_day_alone_is_not_corrected() throws SQLException {
        var payment = capturedPayment();
        damage("UPDATE ledger.journal_entry SET accounting_date = accounting_date + 1");

        expectProblem(correct(payment, REASON), HttpStatus.CONFLICT, "ENTRY_ALREADY_CORRECT");

        assertThat(entries()).isEqualTo(1);
        // The entry still has the wrong day, so the final check would rightly complain.
        TestDatabase.emptyTables();
    }

    @Test
    void a_corrected_entry_can_be_corrected_again() {
        var payment = capturedPayment();
        damage(SWAP_SIDES);
        correct(payment, REASON).expectStatus().isNoContent();
        damage(SWAP_SIDES + " WHERE entry_id = (SELECT id FROM ledger.journal_entry WHERE revision = 3)");

        correct(payment, REASON).expectStatus().isNoContent();

        assertThat(entries()).isEqualTo(5);
        expectCaptures(100_000);
        expectCorrections(2);
    }

    /** The capture is processed but not committed. Without waiting, the correction would see an uncaptured payment. */
    @Test
    void a_correction_waits_for_a_capture_that_is_being_processed() throws Exception {
        var payment = registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        var claim = inbox.claimNext().orElseThrow();
        var event = (Understood) EventReader.read(claim.body(), claim.receivedAt());

        var answer = transaction.execute(status -> {
            processor.process(claim, event);
            var waiting = answerTo(payment);
            LockWaits.awaitOneBlockedSession();
            return waiting;
        });

        assertThat(answer.join()).isEqualTo(409);
        expectCaptures(100_000);
    }

    /** What happens after a double click, or when the first answer was lost. */
    @Test
    void the_same_request_again_changes_nothing() {
        var payment = capturedPayment();
        damage(SWAP_SIDES);
        correct(payment, REASON).expectStatus().isNoContent();

        expectProblem(correct(payment, REASON), HttpStatus.CONFLICT, "ENTRY_ALREADY_CORRECT");

        assertThat(corrections()).hasSize(1);
        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void of_two_corrections_at_the_same_moment_one_is_made() throws Exception {
        var payment = capturedPayment();
        damage(SWAP_SIDES);

        Stream<CompletableFuture<Integer>> answers;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            // A shared lock: only a request that wants the payment for itself has to wait for it.
            blocker.createStatement().execute("SELECT FROM payments.payment FOR SHARE");
            answers = Stream.of(answerTo(payment), answerTo(payment));
            LockWaits.awaitBlockedSessions(2);
            blocker.rollback();
        }

        assertThat(answers.map(CompletableFuture::join)).containsExactlyInAnyOrder(204, 409);
        assertThat(corrections()).hasSize(1);
        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void the_operator_the_wrong_entry_and_the_reason_are_recorded_in_the_same_transaction() {
        var payment = capturedPayment();
        damage(SWAP_SIDES);
        var wrongEntry = database.sql("SELECT id FROM ledger.journal_entry")
                .query(UUID.class)
                .single();

        correct(payment, REASON).expectStatus().isNoContent();

        assertThat(corrections()).containsExactly("operator " + wrongEntry + " release 12 swapped the accounts");
        assertThat(asSuperuser("""
                        SELECT xmin::text FROM ledger.journal_entry WHERE revision > 1
                        UNION SELECT xmin::text FROM audit.operator_action WHERE action = 'CAPTURE_ENTRY_CORRECTED'""")).hasSize(1);
        assertThat(database.sql("SELECT DISTINCT correlation_id FROM ledger.journal_entry WHERE revision > 1")
                        .query(UUID.class)
                        .list())
                .hasSize(1);
        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void without_an_audit_row_nothing_is_posted() throws SQLException {
        var payment = capturedPayment();
        damage(SWAP_SIDES);

        assertThat(Rejection.of(() -> correction.correct(payment, "no operator", null))
                        .sqlState())
                .isEqualTo(NOT_NULL_VIOLATION);

        assertThat(entries()).isEqualTo(1);
        // The entry is still the damaged one, so the final check would rightly complain.
        TestDatabase.emptyTables();
    }

    @Test
    void if_the_commit_fails_nothing_is_saved_and_the_request_can_be_repeated() throws SQLException {
        var payment = capturedPayment();
        damage(SWAP_SIDES);
        asOwner("""
                CREATE FUNCTION ledger.fail_at_commit() RETURNS trigger LANGUAGE plpgsql AS
                    $$ BEGIN RAISE EXCEPTION 'simulated' USING ERRCODE = '40001'; END $$""");
        asOwner("""
                CREATE CONSTRAINT TRIGGER fail_at_commit AFTER INSERT ON ledger.journal_entry
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION ledger.fail_at_commit()""");
        try {
            correct(payment, REASON).expectStatus().is5xxServerError();

            assertThat(entries()).isEqualTo(1);
            assertThat(corrections()).isEmpty();
        } finally {
            asOwner("DROP FUNCTION ledger.fail_at_commit() CASCADE");
        }

        correct(payment, REASON).expectStatus().isNoContent();

        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void the_merchant_is_not_told_again() {
        var payment = capturedPayment();
        damage(SWAP_SIDES);

        correct(payment, REASON).expectStatus().isNoContent();

        assertThat(database.sql("SELECT count(*) FROM messaging.outbox_event")
                        .query(Long.class)
                        .single())
                .isEqualTo(1);
        expectCaptures(100_000);
        expectCorrections(1);
    }

    @Test
    void a_payment_that_is_not_captured_has_no_entry_to_correct() {
        var payment = registerPayment("pay_1", 100_000);

        expectProblem(correct(payment, REASON), HttpStatus.CONFLICT, "PAYMENT_NOT_CAPTURED");
    }

    @Test
    void an_unknown_payment_is_not_found() {
        expectProblem(correct(UUID.randomUUID(), REASON), HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"reason\": \"  \"}", "{\"reason\": \"two\\nlines\"}"})
    void a_correction_needs_a_reason(String body) {
        var payment = capturedPayment();

        correct(payment, body).expectStatus().isBadRequest();

        expectCaptures(100_000);
    }

    @Test
    void a_correction_is_refused_without_credentials() {
        http.post()
                .uri("/api/v1/payments/{id}/capture-entry/correct", UUID.randomUUID())
                .contentType(MediaType.APPLICATION_JSON)
                .body(REASON)
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    private UUID capturedPayment() {
        var payment = registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();
        return payment;
    }

    private static void damage(String mistake) {
        asSuperuser("SET session_replication_role = replica; " + mistake);
    }

    private ResponseSpec correct(UUID payment, String body) {
        return http.post()
                .uri("/api/v1/payments/{id}/capture-entry/correct", payment)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private CompletableFuture<Integer> answerTo(UUID payment) {
        return CompletableFuture.supplyAsync(
                () -> correct(payment, REASON).returnResult().getStatus().value());
    }

    private static void expectProblem(ResponseSpec answer, HttpStatus status, String code) {
        answer.expectStatus().isEqualTo(status).expectBody().jsonPath("$.code").isEqualTo(code);
    }

    private static List<String> corrections() {
        return asSuperuser("""
                        SELECT operator || ' ' || subject_id || ' ' || reason AS action FROM audit.operator_action
                        WHERE action = 'CAPTURE_ENTRY_CORRECTED'""").stream().map(row -> (String) row.get("action")).toList();
    }

    private long entries() {
        return database.sql("SELECT count(*) FROM ledger.journal_entry")
                .query(Long.class)
                .single();
    }

    private static void asOwner(String statement) throws SQLException {
        try (var owner = TestDatabase.connect(Role.OWNER);
                var command = owner.createStatement()) {
            command.execute(statement);
        }
    }
}
