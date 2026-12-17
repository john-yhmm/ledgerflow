package io.ledgerflow.payments;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param providers for each provider name its active secrets. Two are active only while a secret is being replaced.
 */
@ConfigurationProperties("ledgerflow.webhooks")
record WebhookProperties(Map<String, List<String>> providers) {

    @Override
    public String toString() {
        return "WebhookProperties[" + (providers == null ? "" : providers.keySet()) + "]";
    }
}
