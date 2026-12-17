package io.ledgerflow.payments;

import io.ledgerflow.payments.WebhookVerifier.VerifiedWebhook;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** The stored webhooks and the state of their processing. */
@Component
class Inbox {

    private final JdbcClient database;

    Inbox(JdbcClient database) {
        this.database = database;
    }

    /**
     * Stores a webhook. When this returns, it is committed: a single statement outside a transaction commits by itself.
     *
     * @return false if the same delivery was stored before
     */
    boolean store(VerifiedWebhook webhook, UUID correlationId) {
        return database.sql("""
                        INSERT INTO payments.provider_event
                            (id, provider, webhook_id, body, sent_at, signature, key_id, correlation_id)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (provider, webhook_id, body_sha256) DO NOTHING""")
                        .params(
                                UUID.randomUUID(),
                                webhook.provider(),
                                webhook.webhookId(),
                                webhook.body(),
                                webhook.sentAt().atOffset(ZoneOffset.UTC),
                                webhook.signature(),
                                webhook.keyId(),
                                correlationId)
                        .update()
                == 1;
    }
}
