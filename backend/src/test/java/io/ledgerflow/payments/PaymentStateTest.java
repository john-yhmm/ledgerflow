package io.ledgerflow.payments;

import static io.ledgerflow.payments.Payment.Outcome.CHANGED;
import static io.ledgerflow.payments.Payment.Outcome.CONTRADICTION;
import static io.ledgerflow.payments.Payment.Outcome.UNCHANGED;
import static io.ledgerflow.payments.PaymentStatus.AUTHORIZED;
import static io.ledgerflow.payments.PaymentStatus.CAPTURED;
import static io.ledgerflow.payments.PaymentStatus.FAILED;
import static io.ledgerflow.payments.PaymentStatus.PENDING;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.payments.Payment.Outcome;
import io.ledgerflow.payments.ProviderReport.Authorized;
import io.ledgerflow.payments.ProviderReport.Captured;
import io.ledgerflow.payments.ProviderReport.Failed;
import io.ledgerflow.shared.Money;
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

    private static final ProviderReport AUTHORIZED_REPORT = new Authorized();
    private static final ProviderReport FAILED_REPORT = new Failed();
    private static final ProviderReport CAPTURED_REPORT = new Captured(EXPECTED);
    private static final ProviderReport WRONG_AMOUNT = new Captured(Money.thb(100_001));
    private static final ProviderReport WRONG_CURRENCY = new Captured(new Money(100_000, Currency.getInstance("USD")));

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
                Arguments.of(PENDING, WRONG_AMOUNT, PENDING, CONTRADICTION),
                Arguments.of(PENDING, WRONG_CURRENCY, PENDING, CONTRADICTION),
                //
                Arguments.of(AUTHORIZED, AUTHORIZED_REPORT, AUTHORIZED, UNCHANGED),
                Arguments.of(AUTHORIZED, FAILED_REPORT, FAILED, CHANGED),
                Arguments.of(AUTHORIZED, CAPTURED_REPORT, CAPTURED, CHANGED),
                Arguments.of(AUTHORIZED, WRONG_AMOUNT, AUTHORIZED, CONTRADICTION),
                Arguments.of(AUTHORIZED, WRONG_CURRENCY, AUTHORIZED, CONTRADICTION),
                //
                Arguments.of(FAILED, AUTHORIZED_REPORT, FAILED, UNCHANGED),
                Arguments.of(FAILED, FAILED_REPORT, FAILED, UNCHANGED),
                Arguments.of(FAILED, CAPTURED_REPORT, CAPTURED, CHANGED),
                Arguments.of(FAILED, WRONG_AMOUNT, FAILED, CONTRADICTION),
                Arguments.of(FAILED, WRONG_CURRENCY, FAILED, CONTRADICTION),
                //
                Arguments.of(CAPTURED, AUTHORIZED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, FAILED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, CAPTURED_REPORT, CAPTURED, UNCHANGED),
                Arguments.of(CAPTURED, WRONG_AMOUNT, CAPTURED, CONTRADICTION),
                Arguments.of(CAPTURED, WRONG_CURRENCY, CAPTURED, CONTRADICTION));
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
        for (var reports : sequences(4, AUTHORIZED_REPORT, FAILED_REPORT, CAPTURED_REPORT, WRONG_AMOUNT)) {
            var payment = paymentIn(PENDING);
            var withoutContradictions = paymentIn(PENDING);
            for (var report : reports) {
                payment.apply(report);
                if (report != WRONG_AMOUNT) {
                    withoutContradictions.apply(report);
                }
            }

            assertThat(payment.status()).as("after %s", reports).isEqualTo(withoutContradictions.status());
        }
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
