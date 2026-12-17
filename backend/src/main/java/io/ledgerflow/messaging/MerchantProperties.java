package io.ledgerflow.messaging;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Where notifications go. The address comes from the configuration only, never from a request, so nobody can make the
 * application call an address of their choice.
 *
 * @param timeout for connecting, and again for the answer
 */
@ConfigurationProperties("ledgerflow.merchant")
record MerchantProperties(
        URI url, String secret, @DefaultValue("5s") Duration timeout) {

    private static final Duration LONGEST_TIMEOUT = Duration.ofSeconds(30);

    MerchantProperties {
        if (url == null
                || url.getHost() == null
                || !("http".equals(url.getScheme()) || "https".equals(url.getScheme()))) {
            throw new IllegalArgumentException("ledgerflow.merchant.url must be an absolute http or https address");
        }
        if (!timeout.isPositive() || timeout.compareTo(LONGEST_TIMEOUT) > 0) {
            throw new IllegalArgumentException("ledgerflow.merchant.timeout must be above 0 and at most 30 seconds");
        }
    }

    @Override
    public String toString() {
        return "MerchantProperties[url=" + url + ", secret=***, timeout=" + timeout + "]";
    }
}
