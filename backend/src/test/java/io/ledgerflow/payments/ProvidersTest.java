package io.ledgerflow.payments;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import io.ledgerflow.testing.SimpayWebhook;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProvidersTest {

    @Test
    void a_provider_is_known_by_its_secrets() {
        var providers = providers(Map.of("simpay", List.of(SimpayWebhook.CURRENT_SECRET)));

        assertThat(providers.knows("simpay")).isTrue();
        assertThat(providers.knows("otherpay")).isFalse();
    }

    @Test
    void the_application_does_not_start_without_a_provider_or_without_its_secret() {
        assertThatIllegalStateException().isThrownBy(() -> providers(Map.of()));
        assertThatIllegalStateException().isThrownBy(() -> providers(null));
        assertThatIllegalStateException()
                .isThrownBy(() -> providers(Map.of("simpay", List.of())))
                .withMessageContaining("simpay");
    }

    /** Otherwise one provider could send events in the name of the other. */
    @Test
    void two_providers_cannot_share_a_secret() {
        assertThatIllegalStateException()
                .isThrownBy(() -> providers(Map.of(
                        "simpay", List.of(SimpayWebhook.CURRENT_SECRET),
                        "otherpay", List.of(SimpayWebhook.OTHERPAY_SECRET, SimpayWebhook.CURRENT_SECRET))))
                .withMessageNotContaining(SimpayWebhook.CURRENT_SECRET);
    }

    private static Providers providers(Map<String, List<String>> secrets) {
        return new Providers(new WebhookProperties(secrets));
    }
}
