package io.ledgerflow.testing;

import io.ledgerflow.LedgerflowApplication;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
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
        properties = "logging.structured.format.console=")
@AutoConfigureRestTestClient
public abstract class DatabaseTest {

    protected static final String OPERATOR_PASSWORD = "test-operator-password-0123456789";

    @Autowired
    protected RestTestClient http;

    private long[] expectedCaptures;

    /** Amounts in satang, written as literals in the test. */
    protected final void expectCaptures(long... amounts) {
        expectedCaptures = amounts;
    }

    @BeforeEach
    void emptyTheTables() throws SQLException {
        expectedCaptures = new long[0];
        TestDatabase.emptyTables();
    }

    @AfterEach
    void checkTheLedger() throws SQLException {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER)) {
            LedgerOracle.check(superuser, expectedCaptures);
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
    }
}
