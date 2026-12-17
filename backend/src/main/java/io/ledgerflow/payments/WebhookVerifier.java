package io.ledgerflow.payments;

import static java.nio.charset.StandardCharsets.US_ASCII;

import io.ledgerflow.payments.WebhookRejectedException.Reason;
import io.ledgerflow.shared.WebhookSecret;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** Decides whether a request really comes from the provider. Looks at raw bytes only and never at their meaning. */
@Component
class WebhookVerifier {

    private static final Duration TOLERANCE = Duration.ofMinutes(5);

    /** No dot: the signed text is {@code id.timestamp.body}, and a dot in the id would make it ambiguous. */
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private static final Pattern TIMESTAMP = Pattern.compile("[0-9]{10}");
    private static final Pattern SIGNATURES = Pattern.compile("(?=.{1,512}$)[!-~]+( [!-~]+){0,4}");

    private final Providers providers;
    private final Clock clock;

    WebhookVerifier(Providers providers, Clock clock) {
        this.providers = providers;
        this.clock = clock;
    }

    /** Only {@link #verify} can create one, so whatever accepts this type cannot be given an unverified webhook. */
    static final class VerifiedWebhook {

        private final String provider;
        private final String webhookId;
        private final Instant sentAt;
        private final String signature;
        private final String keyId;
        private final byte[] body;

        private VerifiedWebhook(
                String provider, String webhookId, Instant sentAt, String signature, String keyId, byte[] body) {
            this.provider = provider;
            this.webhookId = webhookId;
            this.sentAt = sentAt;
            this.signature = signature;
            this.keyId = keyId;
            this.body = body;
        }

        String provider() {
            return provider;
        }

        String webhookId() {
            return webhookId;
        }

        Instant sentAt() {
            return sentAt;
        }

        String signature() {
            return signature;
        }

        String keyId() {
            return keyId;
        }

        byte[] body() {
            return body;
        }
    }

    VerifiedWebhook verify(String provider, HttpHeaders headers, byte[] body) {
        if (!providers.knows(provider)) {
            throw new WebhookRejectedException(Reason.PROVIDER_UNKNOWN);
        }
        var id = single(headers, "webhook-id", ID);
        var timestamp = Long.parseLong(single(headers, "webhook-timestamp", TIMESTAMP));
        var signatures = single(headers, "webhook-signature", SIGNATURES);

        var sentAt = Instant.ofEpochSecond(timestamp);
        if (Duration.between(sentAt, clock.instant()).abs().compareTo(TOLERANCE) > 0) {
            throw new WebhookRejectedException(Reason.TIMESTAMP_OUTSIDE_TOLERANCE);
        }
        var candidates = List.of(signatures.split(" "));
        for (var secret : providers.secretsOf(provider)) {
            if (matches(secret, id, timestamp, body, candidates)) {
                return new VerifiedWebhook(provider, id, sentAt, signatures, secret.keyId(), body);
            }
        }
        throw new WebhookRejectedException(Reason.SIGNATURE_WRONG);
    }

    private static boolean matches(
            WebhookSecret secret, String id, long timestamp, byte[] body, List<String> candidates) {
        var expected = secret.sign(id, timestamp, body).getBytes(US_ASCII);
        // Takes the same time wherever the first difference is, so timing does not help to guess a signature.
        return candidates.stream().anyMatch(candidate -> MessageDigest.isEqual(expected, candidate.getBytes(US_ASCII)));
    }

    /** With a repeated header, a proxy and this application could each look at a different value. */
    private static String single(HttpHeaders headers, String name, Pattern format) {
        var values = headers.get(name);
        if (values == null
                || values.size() != 1
                || !format.matcher(values.getFirst()).matches()) {
            throw new WebhookRejectedException(Reason.HEADERS_MALFORMED);
        }
        return values.getFirst();
    }
}
