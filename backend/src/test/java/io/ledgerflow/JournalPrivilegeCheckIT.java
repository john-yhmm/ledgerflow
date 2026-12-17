package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.SimpayWebhook;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class JournalPrivilegeCheckIT extends DatabaseTest {

    @Test
    void the_application_does_not_start_as_the_owner_of_the_journal() {
        var application = new SpringApplicationBuilder(LedgerflowApplication.class);

        assertThatThrownBy(() -> application.run(
                        "--server.port=0",
                        "--spring.datasource.url=" + TestDatabase.url(),
                        "--spring.datasource.username=" + Role.OWNER.username(),
                        "--spring.datasource.password=" + Role.OWNER.password(),
                        "--ledgerflow.operator.password=" + OPERATOR_PASSWORD,
                        "--ledgerflow.webhooks.providers.simpay=" + SimpayWebhook.CURRENT_SECRET,
                        "--ledgerflow.merchant.url=http://127.0.0.1:1/",
                        "--ledgerflow.merchant.secret=" + MerchantServer.SECRET))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ledgerflow_owner can change posted journal rows");
    }

    @Test
    void the_normal_privileges_are_accepted() throws SQLException {
        assertThatCode(() -> checkAfter("SELECT 1")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "GRANT UPDATE ON ledger.journal_entry TO ledgerflow_app",
                "GRANT UPDATE (amount_minor) ON ledger.journal_line TO ledgerflow_app",
                "GRANT DELETE ON ledger.journal_line TO ledgerflow_app",
                "GRANT TRUNCATE ON ledger.journal_entry TO ledgerflow_app"
            })
    void one_privilege_too_many_is_noticed(String grant) {
        assertThatIllegalStateException()
                .isThrownBy(() -> checkAfter(grant))
                .withMessageContaining("ledgerflow_app can change posted journal rows");
    }

    /** Grants inside a transaction that is undone, so that other tests keep the real privileges. */
    private static void checkAfter(String grant) throws SQLException {
        try (var superuser = TestDatabase.connect(Role.SUPERUSER);
                var command = superuser.createStatement()) {
            superuser.setAutoCommit(false);
            command.execute(grant);
            command.execute("SET LOCAL ROLE ledgerflow_app");
            try {
                new JournalPrivilegeCheck(JdbcClient.create(new SingleConnectionDataSource(superuser, true)))
                        .afterSingletonsInstantiated();
            } finally {
                superuser.rollback();
            }
        }
    }
}
