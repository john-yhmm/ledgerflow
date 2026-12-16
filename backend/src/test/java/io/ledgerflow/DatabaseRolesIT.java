package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

class DatabaseRolesIT extends DatabaseTest {

    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    @Autowired
    JdbcClient application;

    @Test
    void the_application_connects_with_its_own_role() {
        assertThat(application.sql("SELECT current_user").query(String.class).single())
                .isEqualTo("ledgerflow_app");
    }

    @ParameterizedTest
    @CsvSource({
        "lock_timeout, 3s",
        "transaction_timeout, 15s",
        "idle_in_transaction_session_timeout, 10s",
        "transaction_isolation, read committed"
    })
    void the_application_role_has_limits(String setting, String value) {
        assertThat(application
                        .sql("SELECT current_setting(?)")
                        .param(setting)
                        .query(String.class)
                        .single())
                .isEqualTo(value);
    }

    @ParameterizedTest
    @EnumSource(names = {"APP", "OWNER"})
    void neither_role_is_privileged(Role role) throws SQLException {
        try (var connection = TestDatabase.connect(role);
                var rows = connection
                        .createStatement()
                        .executeQuery(
                                "SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolreplication OR rolbypassrls"
                                        + " FROM pg_roles WHERE rolname = current_user")) {
            rows.next();
            assertThat(rows.getBoolean(1)).isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "CREATE SCHEMA intruder",
                "CREATE TABLE ledger.intruder (id int)",
                "CREATE TABLE public.intruder (id int)",
                "CREATE TEMPORARY TABLE intruder (id int)",
                "SELECT * FROM flyway.flyway_schema_history",
                "SET ROLE ledgerflow_owner"
            })
    void the_application_cannot_create_objects_or_leave_its_role(String statement) throws SQLException {
        try (var connection = TestDatabase.connect(Role.APP);
                var command = connection.createStatement()) {
            assertThatExceptionOfType(SQLException.class)
                    .isThrownBy(() -> command.execute(statement))
                    .extracting(SQLException::getSQLState)
                    .isEqualTo(INSUFFICIENT_PRIVILEGE);
        }
    }
}
