package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Currency;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Turns the bytes of a webhook into something we can act on, or says why that is not possible. It never repairs or
 * guesses: an amount that is almost right is worse than none. The format is in docs/architecture/webhook-contract.md.
 */
final class EventReader {

    sealed interface Reading {
        EventFacts facts();
    }

    record Understood(EventFacts facts, ProviderReport report) implements Reading {}

    /** A type we do not handle, and no money in it. */
    record Irrelevant(EventFacts facts) implements Reading {}

    record Unusable(EventFacts facts, Reason reason) implements Reading {}

    static final String CAPTURED = "payment.captured";

    private static final Duration CLOCK_DIFFERENCE = Duration.ofMinutes(5);

    /** Nothing can be posted before this. The database checks it as well: journal_entry_within_books. */
    private static final Instant BOOKS_OPEN = Instant.parse("2025-12-31T17:00:00Z"); // 1 January 2026 in Bangkok

    private static final Pattern TYPE = Pattern.compile("[a-z0-9._]{1,64}");
    private static final Pattern PAYMENT_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");

    /** Not the application's mapper: how we read evidence must not change with the settings of our own API. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .build();

    private EventReader() {}

    static Reading read(byte[] body, Instant receivedAt) {
        JsonNode event;
        try {
            event = JSON.readTree(body);
        } catch (JacksonException e) {
            return new Unusable(EventFacts.NONE, Reason.UNREADABLE);
        }
        if (event.isMissingNode()) { // an empty body
            return new Unusable(EventFacts.NONE, Reason.UNREADABLE);
        }
        var data = event.path("data");
        var facts = new EventFacts(
                text(event.path("type"), TYPE),
                text(data.path("paymentId"), PAYMENT_ID),
                amount(data.path("amountMinor")),
                text(data.path("currency"), CURRENCY),
                time(event.path("timestamp")));

        if (facts.type() == null) {
            return new Unusable(facts, Reason.TYPE_INVALID);
        }
        return switch (facts.type()) {
            case "payment.authorized" -> checked(facts, receivedAt, new ProviderReport.Authorized());
            case "payment.failed" -> checked(facts, receivedAt, new ProviderReport.Failed());
            case CAPTURED -> captured(facts, receivedAt);
            // A refund, for example. We cannot book it, but it moves money, so it must not disappear.
            default ->
                data.hasNonNull("amountMinor") ? new Unusable(facts, Reason.TYPE_NOT_SUPPORTED) : new Irrelevant(facts);
        };
    }

    private static Reading captured(EventFacts facts, Instant receivedAt) {
        if (facts.paymentId() == null) {
            return new Unusable(facts, Reason.PAYMENT_ID_INVALID);
        }
        if (facts.amountMinor() == null) {
            return new Unusable(facts, Reason.AMOUNT_INVALID);
        }
        var currency = currency(facts.currency());
        if (currency == null) {
            return new Unusable(facts, Reason.CURRENCY_INVALID);
        }
        var amount = new Money(facts.amountMinor(), currency);
        return checked(facts, receivedAt, new ProviderReport.Captured(amount, facts.occurredAt()));
    }

    /** What every event needs: a payment it is about, and a believable time. The time decides the accounting date. */
    private static Reading checked(EventFacts facts, Instant receivedAt, ProviderReport report) {
        if (facts.paymentId() == null) {
            return new Unusable(facts, Reason.PAYMENT_ID_INVALID);
        }
        var problem = problemWithTime(facts.occurredAt(), receivedAt);
        return problem == null ? new Understood(facts, report) : new Unusable(facts, problem);
    }

    /** @return why an event cannot have happened at this time, or null if it can */
    static Reason problemWithTime(Instant occurredAt, Instant receivedAt) {
        if (occurredAt == null) {
            return Reason.TIME_INVALID;
        }
        // A few minutes are accepted, because clocks differ. Around midnight this can put an event on the next day.
        if (occurredAt.isAfter(receivedAt.plus(CLOCK_DIFFERENCE))) {
            return Reason.TIME_IN_FUTURE;
        }
        return occurredAt.isBefore(BOOKS_OPEN) ? Reason.TIME_BEFORE_BOOKS : null;
    }

    /** Cut to microseconds, which is what PostgreSQL stores. Otherwise a time would differ from its stored copy. */
    private static Instant time(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        try {
            var time = OffsetDateTime.parse(node.stringValue());
            var canBeStored = time.getYear() >= 1 && time.getYear() <= 9999;
            return canBeStored ? time.toInstant().truncatedTo(ChronoUnit.MICROS) : null;
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** The pattern also keeps out characters that PostgreSQL cannot store, such as NUL. */
    private static String text(JsonNode node, Pattern format) {
        return node.isString() && format.matcher(node.stringValue()).matches() ? node.stringValue() : null;
    }

    /** Not {@code asLong()}, which turns text and decimals into some number. */
    private static Long amount(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() > 0 ? node.longValue() : null;
    }

    private static Currency currency(String code) {
        try {
            return code == null ? null : Currency.getInstance(code);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
