package io.ledgerflow.ledger;

import io.ledgerflow.ledger.TrialBalance.Account;
import io.ledgerflow.ledger.TrialBalance.AccountType;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TrialBalanceController {

    private final JdbcClient database;

    TrialBalanceController(JdbcClient database) {
        this.database = database;
    }

    /** One statement, so all accounts are read from the same snapshot. */
    @GetMapping(path = "/api/v1/ledger/trial-balance", produces = MediaType.APPLICATION_JSON_VALUE)
    TrialBalance trialBalance() {
        return TrialBalance.of(database.sql("""
                        SELECT a.code, a.name, a.type,
                               coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'D'), 0) AS debit,
                               coalesce(sum(l.amount_minor) FILTER (WHERE l.side = 'C'), 0) AS credit
                        FROM ledger.ledger_account a
                        LEFT JOIN ledger.journal_line l ON l.account_code = a.code
                        GROUP BY a.code
                        ORDER BY a.code""")
                .query((row, number) -> Account.of(
                        row.getString("code"),
                        row.getString("name"),
                        AccountType.valueOf(row.getString("type")),
                        row.getBigDecimal("debit").toBigIntegerExact(),
                        row.getBigDecimal("credit").toBigIntegerExact()))
                .list());
    }
}
