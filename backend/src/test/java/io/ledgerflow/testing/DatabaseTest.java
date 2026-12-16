package io.ledgerflow.testing;

import io.ledgerflow.LedgerflowApplication;
import io.ledgerflow.testing.TestDatabase.Role;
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

    @DynamicPropertySource
    static void connectAsTheApplicationRole(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", TestDatabase::url);
        registry.add("spring.datasource.password", Role.APP::password);
        registry.add("ledgerflow.operator.password", () -> OPERATOR_PASSWORD);
    }
}
