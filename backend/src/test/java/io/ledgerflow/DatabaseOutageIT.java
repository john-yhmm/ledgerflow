package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/** The database is busy, or it stops answering while its connections stay open, so that nothing reports an error. */
class DatabaseOutageIT extends DatabaseTest {

    @Autowired
    JdbcClient database;

    @Autowired
    DataSource pool;

    @Autowired
    TransactionTemplate transaction;

    private boolean paused;

    @AfterEach
    void resume() {
        if (paused) {
            TestDatabase.resume();
            paused = false;
        }
        await("the application to recover")
                .atMost(Duration.ofSeconds(60))
                .ignoreExceptions()
                .until(() ->
                        database.sql("SELECT 1").query(Integer.class).single().equals(1));
    }

    /** The usual case: the database works, but nobody gets a connection. The provider must hear that soon. */
    @Test
    void with_all_connections_in_use_a_webhook_gets_503_within_seconds() throws SQLException {
        var taken = new ArrayList<Connection>();
        try {
            for (var i = 0; i < 10; i++) {
                taken.add(pool.getConnection());
            }

            assertThat(assertTimeoutPreemptively(Duration.ofSeconds(5), this::sendWebhook))
                    .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
        } finally {
            for (var connection : taken) {
                connection.close();
            }
        }
        assertThat(storedEvents()).isZero();
    }

    /** A connection that was used a moment ago is not tested before use, so this takes until the driver gives up. */
    @Test
    void a_webhook_is_never_acknowledged_by_a_frozen_database() {
        pause();

        assertThat(assertTimeoutPreemptively(Duration.ofSeconds(40), this::sendWebhook))
                .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE.value());
    }

    /** The thread that sends notifications is alone. If it waited forever, nothing would be sent until a restart. */
    @Test
    void a_statement_without_an_answer_ends_by_itself() {
        assertTimeoutPreemptively(
                Duration.ofSeconds(40),
                () -> assertThatExceptionOfType(DataAccessException.class)
                        .isThrownBy(() -> transaction.executeWithoutResult(status -> {
                            database.sql("SELECT 1").query(Integer.class).single();
                            pause();
                            database.sql("SELECT 2").query(Integer.class).single();
                        })));
    }

    private void pause() {
        TestDatabase.pause();
        paused = true;
    }

    private int sendWebhook() {
        var webhook = SimpayWebhook.of("msg_1", "{}");
        return http.post()
                .uri("/webhooks/simpay")
                .contentType(MediaType.APPLICATION_JSON)
                .header("webhook-id", webhook.id())
                .header("webhook-timestamp", Long.toString(webhook.timestamp()))
                .header("webhook-signature", webhook.signature())
                .body(webhook.body())
                .exchange()
                .returnResult()
                .getStatus()
                .value();
    }

    private long storedEvents() {
        return database.sql("SELECT count(*) FROM payments.provider_event")
                .query(Long.class)
                .single();
    }
}
