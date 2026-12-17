package io.ledgerflow;

import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Kills the packaged application at the two places that matter most. The application of the test itself has its workers
 * switched off and is used only to fill the inbox.
 */
class CrashRecoveryIT extends DatabaseTest {

    private final MerchantServer merchant = MerchantServer.instance();

    @Autowired
    JdbcClient database;

    @BeforeEach
    void theMerchantAccepts() {
        merchant.reset();
    }

    @Test
    void killed_inside_the_processing_transaction_nothing_is_lost_or_doubled() throws Exception {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));

        int backend;
        try (var blocker = TestDatabase.connect(Role.SUPERUSER)) {
            blocker.setAutoCommit(false);
            // Lets the transaction update the payment and post the entry, and stops it at the outbox event.
            blocker.createStatement().execute("LOCK TABLE messaging.outbox_event IN SHARE MODE");

            var application = PackagedApplication.start("killed-while-processing");
            backend = LockWaits.awaitBlockedStatement("INSERT INTO messaging.outbox_event", Duration.ofSeconds(60));
            application.kill();
            blocker.rollback();
        }
        LockWaits.awaitEndOfSession(backend);

        assertThat(one("SELECT status FROM payments.payment")).isEqualTo("PENDING");
        assertThat(one("SELECT count(*)::text FROM ledger.journal_entry")).isEqualTo("0");
        assertThat(one("SELECT count(*)::text FROM messaging.outbox_event")).isEqualTo("0");
        assertThat(one("SELECT status || ' ' || attempts FROM payments.provider_event"))
                .as("the attempt was counted although the process died")
                .isEqualTo("RECEIVED 1");

        skipTheWait("payments.provider_event");
        try (var _ = PackagedApplication.start("restarted-after-processing")) {
            await("the notification")
                    .atMost(Duration.ofSeconds(60))
                    .until(() -> one("SELECT coalesce(max(status), '') FROM messaging.outbox_event")
                            .equals("PUBLISHED"));
        }

        expectCaptures(100_000);
        assertThat(one("SELECT status || ' ' || attempts FROM payments.provider_event"))
                .isEqualTo("PROCESSED 2");
        assertThat(merchant.received()).hasSize(1);
    }

    @Test
    void killed_after_sending_the_notification_is_sent_again_with_the_same_id() throws Exception {
        registerPayment("pay_1", 100_000);
        deliver("msg_1", captured("pay_1", 100_000));
        var arrived = new CountDownLatch(1);
        var applicationIsDead = new CountDownLatch(1);
        merchant.behave(exchange -> {
            // The merchant has the notification. The application will never hear about it.
            arrived.countDown();
            awaitQuietly(applicationIsDead);
        });

        var application = PackagedApplication.start("killed-while-sending");
        assertThat(arrived.await(60, TimeUnit.SECONDS)).isTrue();
        application.kill();
        applicationIsDead.countDown();

        assertThat(one("SELECT status || ' ' || attempts FROM messaging.outbox_event"))
                .isEqualTo("PENDING 1");

        merchant.behave(MerchantServer.status(204));
        skipTheWait("messaging.outbox_event");
        try (var _ = PackagedApplication.start("restarted-after-sending")) {
            await("the second delivery")
                    .atMost(Duration.ofSeconds(60))
                    .until(() -> one("SELECT status || ' ' || attempts FROM messaging.outbox_event")
                            .equals("PUBLISHED 2"));
        }

        expectCaptures(100_000);
        assertThat(merchant.received()).hasSize(2);
        assertThat(merchant.received().get(1).id())
                .isEqualTo(merchant.received().get(0).id());
        assertThat(merchant.received().get(1).body())
                .isEqualTo(merchant.received().get(0).body());
    }

    /** Instead of waiting a minute until the claim of the dead process expires. */
    private void skipTheWait(String table) {
        assertThat(database.sql("UPDATE " + table + " SET next_attempt_at = now() WHERE next_attempt_at > now()")
                        .update())
                .as("the row was still hidden by the claim")
                .isEqualTo(1);
    }

    private String one(String sql) {
        return database.sql(sql).query(String.class).single();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
