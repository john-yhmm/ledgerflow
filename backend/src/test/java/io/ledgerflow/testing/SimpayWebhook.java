package io.ledgerflow.testing;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A webhook as the simulated provider sends it. Signs with its own code and not with the application's, so that a
 * mistake in the application cannot confirm itself.
 */
public record SimpayWebhook(String id, long timestamp, byte[] body, String signature) {

    public static final String CURRENT_SECRET = secretOf("current-simpay-secret-0000000001");
    public static final String PREVIOUS_SECRET = secretOf("previous-simpay-secret-0000000001");
    public static final String OTHERPAY_SECRET = secretOf("otherpay-secret-0000000000000001");

    /**
     * Test secrets are built from readable text. Written out in base64 they look like real keys, also to GitHub's secret
     * scanning, and a false alarm every time makes it easy to miss a true one.
     */
    public static String secretOf(String text) {
        return "whsec_" + Base64.getEncoder().encodeToString(text.getBytes(UTF_8));
    }

    public static SimpayWebhook of(String id, String body) {
        return signed(id, Instant.now().getEpochSecond(), body.getBytes(UTF_8), CURRENT_SECRET);
    }

    public static SimpayWebhook signed(String id, long timestamp, byte[] body, String secret) {
        return new SimpayWebhook(id, timestamp, body, sign(id, timestamp, body, secret));
    }

    public static String captured(String paymentId, long amountMinor) {
        return """
                {"type": "payment.captured", "timestamp": "2026-12-01T03:00:00Z",
                 "data": {"paymentId": "%s", "amountMinor": %d, "currency": "THB"}}""".formatted(paymentId, amountMinor);
    }

    public static String authorized(String paymentId) {
        return """
                {"type": "payment.authorized", "timestamp": "2026-12-01T02:59:00Z", "data": {"paymentId": "%s"}}""".formatted(paymentId);
    }

    public static String failed(String paymentId) {
        return """
                {"type": "payment.failed", "timestamp": "2026-12-01T02:58:00Z", "data": {"paymentId": "%s"}}""".formatted(paymentId);
    }

    private static String sign(String id, long timestamp, byte[] body, String secret) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.getDecoder().decode(secret.substring("whsec_".length())), "HmacSHA256"));
            mac.update((id + "." + timestamp + ".").getBytes(UTF_8));
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
