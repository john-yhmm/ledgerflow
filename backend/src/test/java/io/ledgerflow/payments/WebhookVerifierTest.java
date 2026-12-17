package io.ledgerflow.payments;

import static io.ledgerflow.payments.WebhookRejectedException.Reason.HEADERS_MALFORMED;
import static io.ledgerflow.payments.WebhookRejectedException.Reason.PROVIDER_UNKNOWN;
import static io.ledgerflow.payments.WebhookRejectedException.Reason.SIGNATURE_WRONG;
import static io.ledgerflow.payments.WebhookRejectedException.Reason.TIMESTAMP_OUTSIDE_TOLERANCE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.ledgerflow.payments.WebhookRejectedException.Reason;
import io.ledgerflow.payments.WebhookVerifier.VerifiedWebhook;
import io.ledgerflow.shared.WebhookSecret;
import io.ledgerflow.testing.SimpayWebhook;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;

class WebhookVerifierTest {

    private static final long NOW = 1_800_000_000;
    private static final byte[] BODY = SimpayWebhook.captured("pay_1", 100_000).getBytes(UTF_8);

    private final WebhookVerifier verifier = new WebhookVerifier(
            new Providers(new WebhookProperties(Map.of(
                    "simpay",
                    List.of(SimpayWebhook.CURRENT_SECRET, SimpayWebhook.PREVIOUS_SECRET),
                    "otherpay",
                    List.of(SimpayWebhook.OTHERPAY_SECRET)))),
            Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC));

    @ParameterizedTest
    @MethodSource("activeSecrets")
    void both_secrets_are_accepted_and_the_one_used_is_known(String secret) {
        var webhook = SimpayWebhook.signed("msg_1", NOW, BODY, secret);

        VerifiedWebhook verified = verify("simpay", webhook);

        assertThat(verified.keyId()).isEqualTo(WebhookSecret.parse(secret).keyId());
        assertThat(verified.body()).isEqualTo(BODY);
        assertThat(verified.webhookId()).isEqualTo("msg_1");
        assertThat(verified.sentAt()).isEqualTo(Instant.ofEpochSecond(NOW));
    }

    static Stream<String> activeSecrets() {
        return Stream.of(SimpayWebhook.CURRENT_SECRET, SimpayWebhook.PREVIOUS_SECRET);
    }

    @Test
    void one_matching_signature_among_several_is_enough() {
        var webhook = signed(NOW);
        var headers = headers(webhook);
        headers.set("webhook-signature", "v1a,unknownVersion v1,AAAA " + webhook.signature());

        assertThat(verifier.verify("simpay", headers, BODY)).isNotNull();
    }

    @ParameterizedTest
    @CsvSource({"-300, true", "300, true", "-301, false", "301, false"})
    void the_timestamp_may_be_five_minutes_off(long offset, boolean accepted) {
        var webhook = signed(NOW + offset);

        if (accepted) {
            assertThat(verify("simpay", webhook)).isNotNull();
        } else {
            assertRejected(TIMESTAMP_OUTSIDE_TOLERANCE, "simpay", headers(webhook), BODY);
        }
    }

    @Test
    void a_changed_body_id_or_timestamp_is_rejected() {
        var changedBody = SimpayWebhook.captured("pay_1", 100_001).getBytes(UTF_8);
        assertRejected(SIGNATURE_WRONG, "simpay", headers(signed(NOW)), changedBody);

        var changedId = headers(signed(NOW));
        changedId.set("webhook-id", "msg_2");
        assertRejected(SIGNATURE_WRONG, "simpay", changedId, BODY);

        var changedTimestamp = headers(signed(NOW));
        changedTimestamp.set("webhook-timestamp", Long.toString(NOW + 1));
        assertRejected(SIGNATURE_WRONG, "simpay", changedTimestamp, BODY);
    }

    @Test
    void a_secret_is_valid_for_its_own_provider_only() {
        var fromOtherpay = SimpayWebhook.signed("msg_1", NOW, BODY, SimpayWebhook.OTHERPAY_SECRET);

        assertThat(verify("otherpay", fromOtherpay)).isNotNull();
        assertRejected(SIGNATURE_WRONG, "simpay", headers(fromOtherpay), BODY);
    }

    @Test
    void an_unknown_provider_is_rejected() {
        assertRejected(PROVIDER_UNKNOWN, "nobody", headers(signed(NOW)), BODY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"webhook-id", "webhook-timestamp", "webhook-signature"})
    void each_header_must_appear_exactly_once(String name) {
        var missing = headers(signed(NOW));
        missing.remove(name);
        assertRejected(HEADERS_MALFORMED, "simpay", missing, BODY);

        var repeated = headers(signed(NOW));
        repeated.add(name, repeated.getFirst(name));
        assertRejected(HEADERS_MALFORMED, "simpay", repeated, BODY);
    }

    @ParameterizedTest
    @CsvSource(
            delimiter = '|',
            value = {
                "webhook-id        | msg.1",
                "webhook-id        | msg 1",
                "webhook-id        | ''",
                "webhook-timestamp | -1800000000",
                "webhook-timestamp | 1800000000000",
                "webhook-timestamp | 1800000000.0",
                "webhook-timestamp | now",
                "webhook-signature | ''",
                "webhook-signature | v1,a v1,b v1,c v1,d v1,e v1,f"
            })
    void malformed_headers_are_rejected(String name, String value) {
        var headers = headers(signed(NOW));
        headers.set(name, value);

        assertRejected(HEADERS_MALFORMED, "simpay", headers, BODY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"v1,", "v1", "v2,AAAA", ",", "v1,AAAA"})
    void a_signature_that_does_not_match_is_rejected(String signature) {
        var headers = headers(signed(NOW));
        headers.set("webhook-signature", signature);

        assertRejected(SIGNATURE_WRONG, "simpay", headers, BODY);
    }

    @Test
    void a_signature_under_another_version_name_is_rejected() {
        var headers = headers(signed(NOW));
        headers.set("webhook-signature", headers.getFirst("webhook-signature").replace("v1,", "v2,"));

        assertRejected(SIGNATURE_WRONG, "simpay", headers, BODY);
    }

    private VerifiedWebhook verify(String provider, SimpayWebhook webhook) {
        return verifier.verify(provider, headers(webhook), webhook.body());
    }

    private void assertRejected(Reason reason, String provider, HttpHeaders headers, byte[] body) {
        assertThatExceptionOfType(WebhookRejectedException.class)
                .isThrownBy(() -> verifier.verify(provider, headers, body))
                .extracting(WebhookRejectedException::reason)
                .isEqualTo(reason);
    }

    private static SimpayWebhook signed(long timestamp) {
        return SimpayWebhook.signed("msg_1", timestamp, BODY, SimpayWebhook.CURRENT_SECRET);
    }

    private static HttpHeaders headers(SimpayWebhook webhook) {
        var headers = new HttpHeaders();
        headers.add("webhook-id", webhook.id());
        headers.add("webhook-timestamp", Long.toString(webhook.timestamp()));
        headers.add("webhook-signature", webhook.signature());
        return headers;
    }
}
