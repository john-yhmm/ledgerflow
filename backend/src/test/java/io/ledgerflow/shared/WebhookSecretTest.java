package io.ledgerflow.shared;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.ledgerflow.testing.SimpayWebhook;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookSecretTest {

    /**
     * The example key from the public documentation of the scheme. In two parts, because GitHub's secret scanning takes it
     * for a real one.
     */
    private static final String PUBLISHED_KEY = "MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

    private static final String PUBLISHED_SECRET = "whsec_" + PUBLISHED_KEY;

    /** The example published with the scheme. It was also checked with openssl, see the engineering note. */
    @Test
    void signs_like_the_published_example() {
        var signature = WebhookSecret.parse(PUBLISHED_SECRET)
                .sign("msg_p5jXN8AQM9LWM0D4loKWxJek", 1614265330, "{\"test\": 2432232314}".getBytes(UTF_8));

        assertThat(signature).isEqualTo("v1,g0hM9SsE+OTPJTGt/tmIKtSyZlE3uFJELVlNIOLJ1OE=");
    }

    @Test
    void the_key_id_identifies_the_key_and_is_not_part_of_it() {
        var secret = WebhookSecret.parse(PUBLISHED_SECRET);
        var other = WebhookSecret.parse("whsec_" + Base64.getEncoder().encodeToString(new byte[32]));

        assertThat(secret.keyId())
                .matches("[0-9a-f]{12}")
                .isEqualTo(WebhookSecret.parse(PUBLISHED_SECRET).keyId())
                .isNotEqualTo(other.keyId());
    }

    @Test
    void the_secret_is_not_part_of_the_text_form() {
        assertThat(WebhookSecret.parse(PUBLISHED_SECRET)).asString().doesNotContain(PUBLISHED_KEY);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                PUBLISHED_KEY, // no prefix
                "whsec_", // empty
                "whsec_not*base64*not*base64*not*base64*" // not base64
            })
    void a_malformed_secret_is_refused_without_repeating_it(String text) {
        assertRefused(text);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 23, 65})
    void a_secret_that_is_too_short_or_too_long_is_refused(int bytes) {
        assertRefused(SimpayWebhook.secretOf("x".repeat(bytes)));
    }

    @ParameterizedTest
    @ValueSource(ints = {24, 64})
    void the_shortest_and_the_longest_secret_are_accepted(int bytes) {
        assertThat(WebhookSecret.parse(SimpayWebhook.secretOf("x".repeat(bytes))))
                .isNotNull();
    }

    private static void assertRefused(String text) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> WebhookSecret.parse(text))
                .withMessage("A webhook secret must be whsec_ followed by 24 to 64 bytes in base64")
                .withNoCause();
    }
}
