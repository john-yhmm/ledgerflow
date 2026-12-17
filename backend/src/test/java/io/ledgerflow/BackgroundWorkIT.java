package io.ledgerflow;

import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class BackgroundWorkIT extends DatabaseTest {

    private final MerchantServer merchant = MerchantServer.instance();

    @Autowired
    JdbcClient database;

    @Test
    void a_merchant_that_does_not_answer_does_not_stop_the_capture_of_other_payments() throws Exception {
        merchant.reset();
        registerPayment("pay_1", 100_000);
        registerPayment("pay_2", 2_550);
        var called = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        merchant.behave(exchange -> {
            called.countDown();
            try {
                release.await(60, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(204, -1);
        });
        deliver("msg_1", captured("pay_1", 100_000));

        try (var _ = PackagedApplication.start(
                "slow-merchant", merchant.url(), Map.of("LEDGERFLOW_MERCHANT_TIMEOUT", "30s"))) {
            assertThat(called.await(60, TimeUnit.SECONDS)).isTrue();

            deliver("msg_2", captured("pay_2", 2_550));
            await("the second capture, while the merchant is still silent")
                    .atMost(Duration.ofSeconds(10))
                    .until(() -> database.sql("SELECT count(*) FROM payments.payment WHERE status = 'CAPTURED'")
                                    .query(Long.class)
                                    .single()
                            == 2);
            assertThat(merchant.received()).hasSize(1);
            release.countDown();
            await("both notifications")
                    .atMost(Duration.ofSeconds(20))
                    .until(() -> database.sql("SELECT count(*) FROM messaging.outbox_event WHERE status = 'PUBLISHED'")
                                    .query(Long.class)
                                    .single()
                            == 2);
        } finally {
            release.countDown();
        }

        expectCaptures(100_000, 2_550);
    }
}
