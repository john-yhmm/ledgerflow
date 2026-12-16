package io.ledgerflow;

import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Stops the application before it accepts requests if its database role could change posted journal rows. That happens
 * when it is started with the wrong login, or when a migration grants too much.
 */
@Component
class JournalPrivilegeCheck implements SmartInitializingSingleton {

    private final JdbcClient database;

    JournalPrivilegeCheck(JdbcClient database) {
        this.database = database;
    }

    @Override
    public void afterSingletonsInstantiated() {
        var result = database.sql("""
                        SELECT current_user AS role,
                               bool_or(has_table_privilege(journal.name, 'UPDATE, DELETE, TRUNCATE')
                                   OR has_any_column_privilege(journal.name, 'UPDATE')) AS can_change
                        FROM (VALUES ('ledger.journal_entry'), ('ledger.journal_line')) AS journal (name)""").query().singleRow();
        if (!Boolean.FALSE.equals(result.get("can_change"))) {
            throw new IllegalStateException("Database role " + result.get("role")
                    + " can change posted journal rows. The application must run as ledgerflow_app.");
        }
    }
}
