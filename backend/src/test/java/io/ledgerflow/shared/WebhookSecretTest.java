package io.ledgerflow.shared;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebhookSecretTest {

    private static final String PUBLISHED_SECRET = "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw";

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
        assertThat(WebhookSecret.parse(PUBLISHED_SECRET)).asString().doesNotContain("MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLaSw", // no prefix
                "whsec_", // empty
                "whsec_MfKQ9r8GKYqrTwjUPD8ILPZIo2LaLQ==", // 23 bytes
                "whsec_not*base64*not*base64*not*base64*" // not base64
            })
    void a_weak_or_malformed_secret_is_refused_without_repeating_it(String text) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> WebhookSecret.parse(text))
                .withMessage("A webhook secret must be whsec_ followed by 24 to 64 bytes in base64")
                .withNoCause();
    }
}
