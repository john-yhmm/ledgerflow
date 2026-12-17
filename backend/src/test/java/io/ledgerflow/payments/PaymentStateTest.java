package io.ledgerflow.payments;

import static io.ledgerflow.payments.Payment.Outcome.CHANGED;
import static io.ledgerflow.payments.Payment.Outcome.SECOND_CAPTURE;
import static io.ledgerflow.payments.Payment.Outcome.UNCHANGED;
import static io.ledgerflow.payments.Payment.Outcome.WRONG_AMOUNT;
import static io.ledgerflow.payments.PaymentStatus.AUTHORIZED;
import static io.ledgerflow.payments.PaymentStatus.CAPTURED;
import static io.ledgerflow.payments.PaymentStatus.FAILED;
import static io.ledgerflow.payments.PaymentStatus.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.ledgerflow.payments.Payment.Outcome;
import io.ledgerflow.payments.ProviderReport.Authorized;
import io.ledgerflow.payments.ProviderReport.Captured;
import io.ledgerflow.payments.ProviderReport.Failed;
import io.ledgerflow.shared.Money;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The state table in docs/domain/domain-model.md, cell by cell, and then every order of events. */
class PaymentStateTest {

    private static final Money EXPECTED = Money.thb(100_000);

    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");

    private static final ProviderReport AUTHORIZED_REPORT = new Authorized();
    private static final ProviderReport FAILED_REPORT = new Failed();
    private static final ProviderReport CAPTURED_REPORT = new Captured(EXPECTED, AT);
    private static final ProviderReport OTHER_AMOUNT = new Captured(Money.thb(100_001), AT);
    private static final ProviderReport OTHER_CURRENCY =
            new Captured(new Money(100_000, Currency.getInstance("USD")), AT);
    private static final ProviderReport CAPTURED_AGAIN = new Captured(EXPECTED, AT.plusSeconds(420));

    @ParameterizedTest(name = "{0} + {1} = {2}, {3}")
    @MethodSource("stateTable")
    void each_event_in_each_state(PaymentStatus from, ProviderReport report, PaymentStatus to, Outcome outcome) {
        var payment = paymentIn(from);

        assertThat(payment.apply(report)).isEqualTo(outcome);
        assertThat(payment.status()).isEqualTo(to);
    }

    static Stream<Arguments> stateTable() {
        return Stream.of(
                Arguments.of(PENDING, AUTHORIZED_REPORT, AUTHORIZED, CHANGED),
                Arguments.of(PENDING, FAILED_REPORT, FAILED, CHANGED),
                Arguments.of(PENDING, CAPTURED_REPORT, CAPTURED, CHANGED),
                Arguments.of(PENDING, OTHER_AMOUNT, PENDING, WRONG_AMOUNT),
                Arguments.of(PENDING, OTHER_CURRENCY, PENDING, WRONG_AMOUNT),
                Arguments.of(PENDING, CAPTURED_AGAIN, CAPTURED, CHANGED),
                //
                Arguments.of(AUTHORIZED, AUTHORIZED_REPORT, AUTHORIZED, UNCHANGED),
                Arguments.of(AUTHORIZED, FAILED_REPORT, FAILED, CHANGED),
                Arguments.of(AUTHORIZED, CAPTURED_REPORT, CAPTURED, CHANGED),
                Arguments.of(AUTHORIZED, OTHER_AMOUNT, AUTHORIZED, WRONG_AMOUNT),
                Arguments.of(AUTHORIZED, OTHER_CURRENCY, AUTHORIZED, WRONG_AMOUNT),
                //
                Arguments.of(FAILED, AUTHORIZED_REPORT, FAILED, UNCHANGED),
                Arguments.of(FAILED, FAILED_REPORT, FAILED, UNCHANGED),
                Arguments.of(FAILED, CAPTURED_REPORT, CAPTURED, CHANGED),
                Arguments.of(FAILED, OTHER_AMOUNT, FAILED, WRONG_AMOUNT),
                Arguments.of(FAILED, OTHER_CURRENCY, FAILED, WRONG_AMOUNT),
                //
                Arguments.of(CAPTURED, AUTHORIZED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, FAILED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, CAPTURED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, OTHER_AMOUNT, CAPTURED, WRONG_AMOUNT),
                Arguments.of(CAPTURED, OTHER_CURRENCY, CAPTURED, WRONG_AMOUNT),
                Arguments.of(CAPTURED, CAPTURED_AGAIN, CAPTURED, SECOND_CAPTURE));
    }

    /** Sequences of one to five events, with repetition: 363 of them. */
    @Test
    void the_final_state_does_not_depend_on_order_or_repetition() {
        for (var reports : sequences(5, AUTHORIZED_REPORT, FAILED_REPORT, CAPTURED_REPORT)) {
            var payment = paymentIn(PENDING);
            reports.forEach(payment::apply);

            var expected = reports.contains(CAPTURED_REPORT)
                    ? CAPTURED
                    : reports.contains(FAILED_REPORT) ? FAILED : AUTHORIZED;
            assertThat(payment.status()).as("after %s", reports).isEqualTo(expected);
        }
    }

    /** The ledger is posted when a payment becomes CAPTURED, so this must happen at most once. */
    @Test
    void a_payment_becomes_captured_at_most_once() {
        for (var reports : sequences(5, AUTHORIZED_REPORT, FAILED_REPORT, CAPTURED_REPORT)) {
            var payment = paymentIn(PENDING);
            var timesCaptured = reports.stream()
                    .filter(report -> payment.apply(report) == CHANGED && payment.status() == CAPTURED)
                    .count();

            assertThat(timesCaptured)
                    .as("captures in %s", reports)
                    .isEqualTo(reports.contains(CAPTURED_REPORT) ? 1 : 0);
        }
    }

    @Test
    void a_contradicting_capture_changes_nothing_wherever_it_appears() {
        for (var reports : sequences(4, AUTHORIZED_REPORT, FAILED_REPORT, CAPTURED_REPORT, OTHER_AMOUNT)) {
            var payment = paymentIn(PENDING);
            var withoutContradictions = paymentIn(PENDING);
            for (var report : reports) {
                payment.apply(report);
                if (report != OTHER_AMOUNT) {
                    withoutContradictions.apply(report);
                }
            }

            assertThat(payment.status()).as("after %s", reports).isEqualTo(withoutContradictions.status());
        }
    }

    /** The provider may have charged the customer twice. The first one stays, and the second must not look normal. */
    @Test
    void of_two_captures_at_different_times_the_second_is_always_reported() {
        for (var reports : sequences(4, AUTHORIZED_REPORT, FAILED_REPORT, CAPTURED_REPORT, CAPTURED_AGAIN)) {
            var payment = paymentIn(PENDING);
            var outcomes = reports.stream().map(payment::apply).toList();
            var first = reports.stream()
                    .filter(Captured.class::isInstance)
                    .findFirst()
                    .orElse(null);

            assertThat(outcomes.contains(SECOND_CAPTURE))
                    .as("second capture reported in %s", reports)
                    .isEqualTo(reports.contains(CAPTURED_REPORT) && reports.contains(CAPTURED_AGAIN));
            assertThat(payment.capturedAt()).isEqualTo(first == null ? null : ((Captured) first).at());
        }
    }

    /** From then on the payment is about the money that arrived, and the registered amount is history. */
    @Test
    void after_an_accepted_amount_later_reports_are_compared_with_that_amount() {
        for (var from : List.of(PENDING, AUTHORIZED, FAILED)) {
            var payment = paymentIn(from);

            assertThat(payment.accept(Money.thb(100_001), AT)).isTrue();

            assertThat(payment.status()).isEqualTo(CAPTURED);
            assertThat(payment.capturedAmount()).isEqualTo(Money.thb(100_001));
            assertThat(payment.expectedAmount()).isEqualTo(EXPECTED);
            assertThat(payment.apply(OTHER_AMOUNT)).isEqualTo(UNCHANGED);
            assertThat(payment.apply(new Captured(Money.thb(100_001), AT.plusSeconds(420))))
                    .isEqualTo(SECOND_CAPTURE);
            assertThat(payment.apply(CAPTURED_REPORT)).isEqualTo(WRONG_AMOUNT);
        }
    }

    @Test
    void a_captured_payment_accepts_no_other_amount() {
        var payment = paymentIn(CAPTURED);

        assertThat(payment.accept(Money.thb(100_001), AT)).isFalse();

        assertThat(payment.capturedAmount()).isEqualTo(EXPECTED);
    }

    @Test
    void another_currency_can_never_be_accepted() {
        var payment = paymentIn(PENDING);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> payment.accept(new Money(100_000, Currency.getInstance("USD")), AT));

        assertThat(payment.status()).isEqualTo(PENDING);
    }

    private static Payment paymentIn(PaymentStatus status) {
        var payment = Payment.expect("simpay", "pay_1", "order-1", EXPECTED);
        switch (status) {
            case PENDING -> {}
            case AUTHORIZED -> payment.apply(AUTHORIZED_REPORT);
            case FAILED -> payment.apply(FAILED_REPORT);
            case CAPTURED -> payment.apply(CAPTURED_REPORT);
        }
        assertThat(payment.status()).isEqualTo(status);
        return payment;
    }

    private static List<List<ProviderReport>> sequences(int longest, ProviderReport... alphabet) {
        var all = new ArrayList<List<ProviderReport>>();
        var previous = List.of(List.<ProviderReport>of());
        for (var length = 1; length <= longest; length++) {
            previous = previous.stream()
                    .flatMap(sequence -> Stream.of(alphabet).map(next -> {
                        var longer = new ArrayList<>(sequence);
                        longer.add(next);
                        return List.copyOf(longer);
                    }))
                    .toList();
            all.addAll(previous);
        }
        return all;
    }
}
