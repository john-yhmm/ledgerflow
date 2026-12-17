package io.ledgerflow.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import io.ledgerflow.testing.MerchantServer;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MerchantPropertiesTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:8090/x", "https://merchant.example/hooks"})
    void a_web_address_is_accepted(String url) {
        assertThat(new MerchantProperties(URI.create(url), MerchantServer.SECRET, TIMEOUT))
                .isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/relative", "file:///etc/passwd", "ftp://merchant.example/x", "http:///nohost"})
    void anything_else_stops_the_application(String url) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MerchantProperties(URI.create(url), MerchantServer.SECRET, TIMEOUT));
    }

    /** It would count as "delivered too late" during every claim, so the same event would be sent in parallel. */
    @ParameterizedTest
    @ValueSource(longs = {0, 31})
    void a_timeout_must_fit_well_into_a_claim(long seconds) {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new MerchantProperties(
                        URI.create("http://127.0.0.1/x"), MerchantServer.SECRET, Duration.ofSeconds(seconds)));
    }

    @Test
    void the_secret_is_not_printed() {
        assertThat(new MerchantProperties(URI.create("http://127.0.0.1/x"), MerchantServer.SECRET, TIMEOUT))
                .asString()
                .doesNotContain(MerchantServer.SECRET);
    }
}
