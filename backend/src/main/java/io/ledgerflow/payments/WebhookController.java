package io.ledgerflow.payments;

import io.ledgerflow.payments.WebhookRejectedException.Reason;
import io.ledgerflow.payments.WebhookVerifier.VerifiedWebhook;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Verifies, stores, answers. A 200 means that the exact bytes are committed and nothing more. What they say is looked at
 * later, so that a problem in processing never depends on the provider sending the webhook again.
 */
@RestController
class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);
    private static final int LARGEST_BODY = 64 * 1024;

    private final WebhookVerifier verifier;
    private final Inbox inbox;
    private final MeterRegistry metrics;

    WebhookController(WebhookVerifier verifier, Inbox inbox, MeterRegistry metrics) {
        this.verifier = verifier;
        this.inbox = inbox;
        this.metrics = metrics;
        // Known from the start with the value 0. Otherwise monitoring cannot see the step from nothing to the first
        // one.
        Stream.of("stored", "repeated", "not_stored", "rejected_too_large").forEach(this::counter);
        Stream.of(Reason.values()).map(WebhookController::resultOf).forEach(this::counter);
    }

    @PostMapping(path = "/webhooks/{provider}", consumes = MediaType.APPLICATION_JSON_VALUE)
    void receive(@PathVariable String provider, @RequestHeader HttpHeaders headers, HttpServletRequest request)
            throws IOException {
        // Not @RequestBody byte[]: that would read a body of any size into memory first.
        var body = request.getInputStream().readNBytes(LARGEST_BODY + 1);
        if (body.length > LARGEST_BODY) {
            count("rejected_too_large");
            throw PaymentProblem.webhookTooLarge();
        }
        try {
            store(verifier.verify(provider, headers, body));
        } catch (WebhookRejectedException e) {
            // The provider name comes from an unverified request, so it is not logged.
            log.atWarn().addKeyValue("reason", e.reason()).log("Webhook rejected");
            count(resultOf(e.reason()));
            throw PaymentProblem.webhookRejected();
        } catch (DataAccessException e) {
            log.error("Webhook could not be stored, the provider has to send it again", e);
            count("not_stored");
            throw PaymentProblem.temporarilyUnavailable();
        }
    }

    private void store(VerifiedWebhook webhook) {
        var correlationId = UUID.randomUUID();
        if (inbox.store(webhook, correlationId)) {
            count("stored");
            log.atInfo()
                    .addKeyValue("correlationId", correlationId)
                    .addKeyValue("provider", webhook.provider())
                    .addKeyValue("webhookId", webhook.webhookId())
                    .log("Webhook stored");
        } else {
            count("repeated");
            log.atInfo()
                    .addKeyValue("provider", webhook.provider())
                    .addKeyValue("webhookId", webhook.webhookId())
                    .log("Webhook was already stored");
        }
    }

    private void count(String result) {
        counter(result).increment();
    }

    private Counter counter(String result) {
        return metrics.counter("ledgerflow.webhooks", "result", result);
    }

    private static String resultOf(Reason reason) {
        return "rejected_" + reason.name().toLowerCase(Locale.ROOT);
    }
}
