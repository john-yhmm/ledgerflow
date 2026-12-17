package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.INSUFFICIENT_PRIVILEGE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.ledgerflow.payments.Payment.Outcome;
import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.Rejection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentStorageIT extends DatabaseTest {

    @Autowired
    PaymentRegistration registration;

    @Autowired
    Payments payments;

    @Autowired
    JdbcClient database;

    @Autowired
    TransactionTemplate transaction;

    private Payment registered;

    @BeforeEach
    void registerOnePayment() {
        registered = registration.register("simpay", "pay_1", "order-1", Money.thb(100_000), "operator");
    }

    @Test
    void a_state_change_is_stored_and_raises_the_version() {
        transaction.executeWithoutResult(status -> {
            var payment = payments.findById(registered.id()).orElseThrow();
            assertThat(payment.apply(new ProviderReport.Authorized())).isEqualTo(Outcome.CHANGED);
        });

        assertThat(database.sql("SELECT status, version, amount_minor FROM payments.payment")
                        .query()
                        .singleRow())
                .containsEntry("status", "AUTHORIZED")
                .containsEntry("version", 1L)
                .containsEntry("amount_minor", 100_000L);
    }

    @Test
    void the_application_may_change_the_status() {
        assertThatCode(() -> database.sql("UPDATE payments.payment SET status = 'FAILED', version = 1")
                        .update())
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE payments.payment SET amount_minor = 1",
                "UPDATE payments.payment SET currency = 'THB'",
                "UPDATE payments.payment SET provider_payment_id = 'pay_2'",
                "UPDATE payments.payment SET order_reference = 'order-2'",
                "UPDATE payments.payment SET created_at = now()",
                "DELETE FROM payments.payment",
                "TRUNCATE payments.payment",
                "UPDATE audit.operator_action SET operator = 'somebody else'",
                "DELETE FROM audit.operator_action",
                """
                INSERT INTO audit.operator_action (operator, action, subject_id, performed_at)
                VALUES ('operator', 'PAYMENT_REGISTERED', gen_random_uuid(), '2020-01-01')"""
            })
    void what_was_expected_and_who_did_it_cannot_be_changed(String statement) {
        assertThat(Rejection.of(() -> database.sql(statement).update()).sqlState())
                .isEqualTo(INSUFFICIENT_PRIVILEGE);
    }

    @Test
    void a_captured_payment_has_a_capture_time_and_no_other_has_one() {
        var rule = new Rejection(CHECK_VIOLATION, "payment_captured_at_when_captured");

        assertThat(Rejection.of(() -> database.sql("UPDATE payments.payment SET status = 'CAPTURED'")
                        .update()))
                .isEqualTo(rule);
        assertThat(Rejection.of(() -> database.sql("UPDATE payments.payment SET captured_at = now()")
                        .update()))
                .isEqualTo(rule);
    }

    @Test
    void a_captured_payment_has_a_captured_amount_and_no_other_has_one() {
        var rule = new Rejection(CHECK_VIOLATION, "payment_money_when_captured");

        assertThat(Rejection.of(
                        () -> database.sql("UPDATE payments.payment SET status = 'CAPTURED', captured_at = now()")
                                .update()))
                .isEqualTo(rule);
        assertThat(Rejection.of(() -> database.sql("UPDATE payments.payment SET captured_amount_minor = 1")
                        .update()))
                .isEqualTo(rule);
    }

    @Test
    void a_captured_amount_is_above_zero() {
        assertThat(Rejection.of(() -> database.sql(
                                "UPDATE payments.payment SET status = 'CAPTURED', captured_at = now(), captured_amount_minor = 0")
                        .update()))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "payment_captured_amount_positive"));
    }

    @Test
    void an_unknown_status_is_rejected() {
        assertThat(Rejection.of(() -> database.sql("UPDATE payments.payment SET status = 'REFUNDED'")
                        .update()))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "payment_status_known"));
    }

    @Test
    void a_requeue_cannot_be_audited_without_a_reason() {
        var insert = "INSERT INTO audit.operator_action (operator, action, subject_id, reason)"
                + " VALUES ('operator', 'PROVIDER_EVENT_REQUEUED', gen_random_uuid(), %s)";

        for (var missing : new String[] {"NULL", "''", "'  '"}) {
            assertThat(Rejection.of(
                            () -> database.sql(insert.formatted(missing)).update()))
                    .isEqualTo(new Rejection(CHECK_VIOLATION, "operator_action_reason_given"));
        }
        assertThat(database.sql(insert.formatted("'amount confirmed by provider'"))
                        .update())
                .isEqualTo(1);
    }
}
