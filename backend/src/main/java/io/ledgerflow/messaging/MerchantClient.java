package io.ledgerflow.messaging;

import static java.nio.charset.StandardCharsets.UTF_8;

import io.ledgerflow.messaging.OutboxQueue.Claim;
import io.ledgerflow.shared.WebhookSecret;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.util.Optional;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** Sends one notification and reports honestly whether the merchant said yes. */
@Component
@EnableConfigurationProperties(MerchantProperties.class)
class MerchantClient {

    private final RestClient http;
    private final MerchantProperties merchant;
    private final WebhookSecret secret;
    private final Clock clock;

    MerchantClient(MerchantProperties merchant, Clock clock) {
        this.merchant = merchant;
        this.secret = WebhookSecret.parse(merchant.secret());
        this.clock = clock;
        // A redirect would send the signed notification to an address that nobody configured.
        var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(merchant.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        requests.setReadTimeout(merchant.timeout());
        this.http = RestClient.builder().requestFactory(requests).build();
    }

    /**
     * @return empty if the merchant answered 2xx; otherwise a short code for what went wrong. After {@code TIMEOUT} and
     *     {@code NO_ANSWER} the merchant may still have processed the notification.
     */
    Optional<String> send(Claim claim) {
        var id = claim.id().toString();
        var timestamp = clock.instant().getEpochSecond();
        var body = claim.payload().getBytes(UTF_8);
        try {
            var status = http.post()
                    .uri(merchant.url())
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("webhook-id", id)
                    .header("webhook-timestamp", Long.toString(timestamp))
                    .header("webhook-signature", secret.sign(id, timestamp, body))
                    .body(body)
                    // Only the status counts. What the merchant writes in the answer is not read.
                    .exchange((request, response) -> response.getStatusCode());
            return status.is2xxSuccessful() ? Optional.empty() : Optional.of("HTTP_" + status.value());
        } catch (ResourceAccessException e) {
            return Optional.of(e.getCause() instanceof HttpTimeoutException ? "TIMEOUT" : "NO_ANSWER");
        }
    }
}
