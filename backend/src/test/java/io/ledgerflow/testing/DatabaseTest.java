package io.ledgerflow.testing;

import io.ledgerflow.LedgerflowApplication;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;

/**
 * Base class for every test that needs the database. The application runs for real, over HTTP, as {@code
 * ledgerflow_app}. Never add {@code @Transactional}: a rollback hides everything that PostgreSQL checks at commit.
 *
 * <p>Each test starts with empty tables and ends with a check of the ledger against the captures it declared with
 * {@link #expectCaptures}. A test that declares nothing expects an empty ledger.
 */
@SpringBootTest(
        classes = LedgerflowApplication.class,
        webEnvironment = WebEnvironment.RANDOM_PORT,
        // Tests call the workers themselves, one step at a time.
        properties = {"logging.structured.format.console=", "ledgerflow.workers.enabled=false"})
@AutoConfigureRestTestClient
public abstract class DatabaseTest {

    protected static final String OPERATOR_PASSWORD = "test-operator-password-0123456789";

    @Autowired
    protected RestTestClient http;

    private long[] expectedCaptures;
    private long[] expectedSuspense;
    private int expectedCorrections;
    private int expectedReleases;
    private boolean paymentsExist;

    /** Amounts in satang, written as literals in the test. Each must belong to a captured payment. */
    protected final void expectCaptures(long... amounts) {
        expectedCaptures = amounts;
    }

    /** For tests of the ledger alone, which post captures of payments that were never registered. */
    protected final void expectCapturesWithoutPayments(long... amounts) {
        expectedCaptures = amounts;
        paymentsExist = false;
    }

    /** Captures that nobody could match to a payment. A test that declares none expects account 2900 to be empty. */
    protected final void expectSuspense(long... amounts) {
        expectedSuspense = amounts;
    }

    /** How many captures left suspense because they were matched after all. */
    protected final void expectReleases(int releases) {
        expectedReleases = releases;
    }

    /** How many entries the test reversed. A test that declares nothing expects none. */
    protected final void expectCorrections(int corrections) {
        expectedCorrections = corrections;
    }

    protected final UUID registerPayment(String providerPaymentId, long amountMinor) {
        var location = http.post()
                .uri("/api/v1/payments")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        {"provider": "simpay", "providerPaymentId": "%1$s", "orderReference": "order-%1$s",
                         "amountMinor": %2$d, "currency": "THB"}""".formatted(providerPaymentId, amountMinor))
                .exchange()
                .expectStatus()
                .isCreated()
                .returnResult()
                .getResponseHeaders()
                .getLocation();
        return UUID.fromString(location.getPath().substring("/api/v1/payments/".length()));
    }

    /** Sends a correctly signed webhook and expects it to be stored. */
    protected final void deliver(String webhookId, String body) {
        deliver("simpay", SimpayWebhook.of(webhookId, body));
    }

    protected final void deliver(String provider, SimpayWebhook webhook) {
        http.post()
                .uri("/webhooks/" + provider)
                .contentType(MediaType.APPLICATION_JSON)
                .header("webhook-id", webhook.id())
                .header("webhook-timestamp", Long.toString(webhook.timestamp()))
                .header("webhook-signature", webhook.signature())
                .body(webhook.body())
                .exchange()
                .expectStatus()
                .isOk();
    }

    /**
     * Reads or prepares what the application may not touch, such as the audit log or the time an event was received. The
     * application's own work is never done this way.
     */
    protected static List<Map<String, Object>> asSuperuser(String sql) {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER)) {
            var database = new JdbcTemplate(new SingleConnectionDataSource(superuser, true));
            if (sql.stripLeading().startsWith("SELECT")) {
                return database.queryForList(sql);
            }
            database.update(sql);
            return List.of();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        expectedCaptures = new long[0];
        expectedSuspense = new long[0];
        expectedCorrections = 0;
        expectedReleases = 0;
        paymentsExist = true;
        TestDatabase.emptyTables();
    }

    @AfterEach
    void checkTheLedger() throws SQLException {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER)) {
            LedgerOracle.check(superuser, expectedCaptures, expectedSuspense);
            LedgerOracle.checkCorrections(superuser, expectedCorrections);
            LedgerOracle.checkReleases(superuser, expectedReleases);
            if (paymentsExist) {
                LedgerOracle.checkPayments(superuser);
                LedgerOracle.checkSuspense(superuser);
            }
        }
    }

    @DynamicPropertySource
    static void connectAsTheApplicationRole(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TestDatabase::url);
        registry.add("spring.datasource.password", Role.APP::password);
        registry.add("ledgerflow.operator.password", () -> OPERATOR_PASSWORD);
        registry.add(
                "ledgerflow.webhooks.providers.simpay",
                () -> SimpayWebhook.CURRENT_SECRET + "," + SimpayWebhook.PREVIOUS_SECRET);
        registry.add("ledgerflow.webhooks.providers.otherpay", () -> SimpayWebhook.OTHERPAY_SECRET);
        registry.add("ledgerflow.merchant.url", MerchantServer.instance()::url);
        registry.add("ledgerflow.merchant.secret", () -> MerchantServer.SECRET);
        registry.add("ledgerflow.merchant.timeout", () -> "500ms");
    }
}
