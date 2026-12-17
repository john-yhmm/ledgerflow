package io.ledgerflow.payments;

import io.ledgerflow.shared.WebhookSecret;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/** The payment providers we work with. Checked at start-up, so that a wrong secret is not found by the first webhook. */
@Component
@EnableConfigurationProperties(WebhookProperties.class)
class Providers {

    private final Map<String, List<WebhookSecret>> secrets = new HashMap<>();

    Providers(WebhookProperties properties) {
        if (properties.providers() == null || properties.providers().isEmpty()) {
            throw new IllegalStateException("No payment provider is configured");
        }
        var keyIds = new HashSet<String>();
        properties.providers().forEach((provider, texts) -> {
            if (texts.isEmpty()) {
                throw new IllegalStateException("Provider " + provider + " has no webhook secret");
            }
            var parsed = texts.stream().map(WebhookSecret::parse).toList();
            for (var secret : parsed) {
                if (!keyIds.add(secret.keyId())) {
                    throw new IllegalStateException("The webhook secret " + secret.keyId()
                            + " is used twice. With a shared secret, one provider could pose as another.");
                }
            }
            secrets.put(provider, parsed);
        });
    }

    boolean knows(String provider) {
        return secrets.containsKey(provider);
    }

    /** Empty for an unknown provider. */
    List<WebhookSecret> secretsOf(String provider) {
        return secrets.getOrDefault(provider, List.of());
    }
}
