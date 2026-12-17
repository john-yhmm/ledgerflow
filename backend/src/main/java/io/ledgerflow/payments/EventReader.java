package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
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

    record Understood(EventFacts facts, ProviderReport report, Instant occurredAt) implements Reading {}

    /** A type we do not handle. */
    record Irrelevant(EventFacts facts) implements Reading {}

    record Unusable(EventFacts facts, Reason reason) implements Reading {}

    private static final Duration CLOCK_DIFFERENCE = Duration.ofMinutes(5);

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
                text(data.path("currency"), CURRENCY));

        if (facts.type() == null) {
            return new Unusable(facts, Reason.TYPE_INVALID);
        }
        return switch (facts.type()) {
            case "payment.authorized" -> withTime(facts, new ProviderReport.Authorized(), event, receivedAt);
            case "payment.failed" -> withTime(facts, new ProviderReport.Failed(), event, receivedAt);
            case "payment.captured" -> {
                if (facts.amountMinor() == null) {
                    yield facts.paymentId() == null
                            ? new Unusable(facts, Reason.PAYMENT_ID_INVALID)
                            : new Unusable(facts, Reason.AMOUNT_INVALID);
                }
                var currency = currency(facts.currency());
                yield currency == null
                        ? new Unusable(facts, Reason.CURRENCY_INVALID)
                        : withTime(
                                facts,
                                new ProviderReport.Captured(new Money(facts.amountMinor(), currency)),
                                event,
                                receivedAt);
            }
            default -> new Irrelevant(facts);
        };
    }

    private static Reading withTime(EventFacts facts, ProviderReport report, JsonNode event, Instant receivedAt) {
        if (facts.paymentId() == null) {
            return new Unusable(facts, Reason.PAYMENT_ID_INVALID);
        }
        var timestamp = event.path("timestamp");
        if (!timestamp.isString()) {
            return new Unusable(facts, Reason.TIME_INVALID);
        }
        Instant occurredAt;
        try {
            occurredAt = OffsetDateTime.parse(timestamp.stringValue()).toInstant();
        } catch (DateTimeException e) {
            return new Unusable(facts, Reason.TIME_INVALID);
        }
        // The time decides the accounting date, so an event cannot come from a day that has not started.
        if (occurredAt.isAfter(receivedAt.plus(CLOCK_DIFFERENCE))) {
            return new Unusable(facts, Reason.TIME_IN_FUTURE);
        }
        return new Understood(facts, report, occurredAt);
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
