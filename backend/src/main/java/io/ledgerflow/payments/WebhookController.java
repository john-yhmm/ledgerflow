package io.ledgerflow.payments;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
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

    WebhookController(WebhookVerifier verifier, Inbox inbox) {
        this.verifier = verifier;
        this.inbox = inbox;
    }

    @PostMapping(path = "/webhooks/{provider}", consumes = MediaType.APPLICATION_JSON_VALUE)
    void receive(@PathVariable String provider, @RequestHeader HttpHeaders headers, HttpServletRequest request)
            throws IOException {
        // Not @RequestBody byte[]: that would read a body of any size into memory first.
        var body = request.getInputStream().readNBytes(LARGEST_BODY + 1);
        if (body.length > LARGEST_BODY) {
            throw PaymentProblem.webhookTooLarge();
        }
        try {
            var webhook = verifier.verify(provider, headers, body);
            var correlationId = UUID.randomUUID();
            var isNew = inbox.store(webhook, correlationId);
            log.atInfo()
                    .addKeyValue("provider", provider)
                    .addKeyValue("webhookId", webhook.webhookId())
                    .addKeyValue("correlationId", isNew ? correlationId : null)
                    .log(isNew ? "Webhook stored" : "Webhook was already stored");
        } catch (WebhookRejectedException e) {
            // The provider name comes from an unverified request, so it is not logged.
            log.atWarn().addKeyValue("reason", e.reason()).log("Webhook rejected");
            throw PaymentProblem.webhookRejected();
        } catch (DataAccessException e) {
            log.error("Webhook could not be stored, the provider has to send it again", e);
            throw PaymentProblem.temporarilyUnavailable();
        }
    }
}
