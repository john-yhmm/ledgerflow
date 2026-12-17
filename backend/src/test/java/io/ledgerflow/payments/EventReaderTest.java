package io.ledgerflow.payments;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.payments.EventReader.Irrelevant;
import io.ledgerflow.payments.EventReader.Understood;
import io.ledgerflow.payments.EventReader.Unusable;
import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.SimpayWebhook;
import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class EventReaderTest {

    private static final Instant RECEIVED_AT = Instant.parse("2026-12-01T03:00:05Z");
    private static final Instant AT = Instant.parse("2026-12-01T03:00:00Z");
    private static final String CAPTURED = SimpayWebhook.captured("pay_1", 100_000);

    @Test
    void a_capture_is_understood() {
        assertThat(read(CAPTURED))
                .isEqualTo(new Understood(
                        new EventFacts("payment.captured", "pay_1", 100_000L, "THB", AT),
                        new ProviderReport.Captured(Money.thb(100_000), AT)));
    }

    @Test
    void authorized_and_failed_need_no_amount() {
        assertThat(read(SimpayWebhook.authorized("pay_1")))
                .isInstanceOfSatisfying(
                        Understood.class,
                        event -> assertThat(event.report()).isEqualTo(new ProviderReport.Authorized()));
        assertThat(read(SimpayWebhook.failed("pay_1")))
                .isInstanceOfSatisfying(
                        Understood.class, event -> assertThat(event.report()).isEqualTo(new ProviderReport.Failed()));
    }

    @Test
    void fields_we_do_not_know_are_ignored() {
        assertThat(read(CAPTURED.replace("\"THB\"", "\"THB\", \"card\": {\"brand\": \"x\"}")))
                .isEqualTo(read(CAPTURED));
    }

    @Test
    void the_time_may_have_any_offset() {
        assertThat(read(CAPTURED.replace("2026-12-01T03:00:00Z", "2026-12-01T10:00:00+07:00")))
                .isEqualTo(read(CAPTURED));
    }

    @Test
    void another_type_is_irrelevant() {
        assertThat(read("{\"type\": \"customer.created\", \"data\": {}}"))
                .isEqualTo(new Irrelevant(new EventFacts("customer.created", null, null, null, null)));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("unusable")
    void what_is_unclear_is_never_guessed(String description, Reason reason, String body) {
        assertThat(read(body))
                .isInstanceOfSatisfying(
                        Unusable.class, event -> assertThat(event.reason()).isEqualTo(reason));
    }

    static Stream<Arguments> unusable() {
        return Stream.of(
                Arguments.of("empty", Reason.UNREADABLE, ""),
                Arguments.of("not JSON", Reason.UNREADABLE, "captured!"),
                Arguments.of("cut off", Reason.UNREADABLE, CAPTURED.substring(0, 80)),
                Arguments.of("two documents", Reason.UNREADABLE, CAPTURED + CAPTURED),
                Arguments.of("an amount given twice", Reason.UNREADABLE, amount("1, \"amountMinor\": 100000")),
                Arguments.of("a list", Reason.TYPE_INVALID, "[]"),
                Arguments.of("null", Reason.TYPE_INVALID, "null"),
                Arguments.of("no type", Reason.TYPE_INVALID, CAPTURED.replace("\"type\"", "\"kind\"")),
                Arguments.of("type with a NUL", Reason.TYPE_INVALID, CAPTURED.replace("payment.captured", "\\u0000")),
                Arguments.of("no payment id", Reason.PAYMENT_ID_INVALID, CAPTURED.replace("paymentId", "id")),
                Arguments.of("payment id with a NUL", Reason.PAYMENT_ID_INVALID, CAPTURED.replace("pay_1", "\\u0000")),
                Arguments.of("payment id as number", Reason.PAYMENT_ID_INVALID, CAPTURED.replace("\"pay_1\"", "1")),
                Arguments.of("no data", Reason.PAYMENT_ID_INVALID, CAPTURED.replace("\"data\"", "\"dada\"")),
                Arguments.of("decimal amount", Reason.AMOUNT_INVALID, amount("100000.99")),
                Arguments.of("decimal without fraction", Reason.AMOUNT_INVALID, amount("100000.0")),
                Arguments.of("amount as text", Reason.AMOUNT_INVALID, amount("\"100000\"")),
                Arguments.of("amount too large", Reason.AMOUNT_INVALID, amount("9223372036854775808")),
                Arguments.of("zero", Reason.AMOUNT_INVALID, amount("0")),
                Arguments.of("negative", Reason.AMOUNT_INVALID, amount("-100000")),
                Arguments.of("no amount", Reason.AMOUNT_INVALID, amount("null")),
                Arguments.of("no currency", Reason.CURRENCY_INVALID, CAPTURED.replace("currency", "cur")),
                Arguments.of("lower-case currency", Reason.CURRENCY_INVALID, CAPTURED.replace("THB", "thb")),
                Arguments.of("invented currency", Reason.CURRENCY_INVALID, CAPTURED.replace("THB", "QQQ")),
                Arguments.of("no time", Reason.TIME_INVALID, CAPTURED.replace("timestamp", "time")),
                Arguments.of("time without offset", Reason.TIME_INVALID, CAPTURED.replace("00Z", "00")),
                Arguments.of("time as number", Reason.TIME_INVALID, time("1764558000")),
                Arguments.of(
                        "time that was never set (Go)", Reason.TIME_BEFORE_BOOKS, time("\"0001-01-01T00:00:00Z\"")),
                Arguments.of(
                        "time that was never set (Unix)", Reason.TIME_BEFORE_BOOKS, time("\"1970-01-01T00:00:00Z\"")),
                Arguments.of(
                        "last moment before the books open",
                        Reason.TIME_BEFORE_BOOKS,
                        time("\"2025-12-31T23:59:59+07:00\"")),
                Arguments.of("year that cannot be stored", Reason.TIME_INVALID, time("\"+999999999-01-01T00:00:00Z\"")),
                Arguments.of("refund", Reason.TYPE_NOT_SUPPORTED, CAPTURED.replace("captured", "refunded")),
                Arguments.of(
                        "refund, unreadable amount",
                        Reason.TYPE_NOT_SUPPORTED,
                        amount("1.5").replace("captured", "refunded")),
                Arguments.of("time in the future", Reason.TIME_IN_FUTURE, time("\"2026-12-01T03:05:06Z\"")));
    }

    @Test
    void a_small_clock_difference_is_accepted() {
        assertThat(read(time("\"2026-12-01T03:05:05Z\""))).isInstanceOf(Understood.class);
    }

    @Test
    void the_first_moment_of_the_books_is_accepted() {
        assertThat(read(time("\"2026-01-01T00:00:00+07:00\""))).isInstanceOf(Understood.class);
    }

    /** PostgreSQL stores microseconds. A finer time would differ from its stored copy and look like a second capture. */
    @Test
    void the_time_is_cut_to_what_can_be_stored() {
        assertThat(read(time("\"2026-12-01T03:00:00.123456789Z\"")).facts().occurredAt())
                .isEqualTo(Instant.parse("2026-12-01T03:00:00.123456Z"));
    }

    /** An operator has to see which payment and how much money an unusable event is about. */
    @Test
    void what_could_be_read_is_kept() {
        assertThat(read(amount("100000.99")).facts())
                .isEqualTo(new EventFacts("payment.captured", "pay_1", null, "THB", AT));
        assertThat(read(CAPTURED.replace("timestamp", "time")).facts())
                .isEqualTo(new EventFacts("payment.captured", "pay_1", 100_000L, "THB", null));
        assertThat(read(time("\"1970-01-01T00:00:00Z\"")).facts().occurredAt()).isEqualTo(Instant.EPOCH);
        assertThat(read("captured!").facts()).isEqualTo(EventFacts.NONE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\":", "[", "{\"type\":{\"b\":"})
    void deep_nesting_is_unreadable_and_not_a_crash(String opening) {
        assertThat(read(opening.repeat(9_000)))
                .isInstanceOfSatisfying(
                        Unusable.class, event -> assertThat(event.reason()).isEqualTo(Reason.UNREADABLE));
    }

    private static EventReader.Reading read(String body) {
        return EventReader.read(body.getBytes(UTF_8), RECEIVED_AT);
    }

    private static String amount(String json) {
        return CAPTURED.replace("100000", json);
    }

    private static String time(String json) {
        return CAPTURED.replace("\"2026-12-01T03:00:00Z\"", json);
    }
}
