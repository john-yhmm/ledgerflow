package io.ledgerflow.ledger;

import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.transaction.support.TransactionTemplate;

class TrialBalanceIT extends DatabaseTest {

    @Autowired
    Ledger ledger;

    @Autowired
    TransactionTemplate transaction;

    @Test
    void an_empty_ledger_lists_all_accounts_with_zero() {
        expectTrialBalance("""
                {
                  "currency": "THB",
                  "accounts": [
                    {"code": "1100", "name": "Provider receivable", "type": "ASSET",
                     "debitMinor": 0, "creditMinor": 0, "balanceMinor": 0},
                    {"code": "2100", "name": "Order funds held pending fulfilment", "type": "LIABILITY",
                     "debitMinor": 0, "creditMinor": 0, "balanceMinor": 0},
                    {"code": "2900", "name": "Unmatched receipts", "type": "LIABILITY",
                     "debitMinor": 0, "creditMinor": 0, "balanceMinor": 0}
                  ],
                  "totalDebitMinor": 0,
                  "totalCreditMinor": 0
                }""");
    }

    @Test
    void balances_are_the_sum_of_all_journal_lines() {
        post(100_000);
        post(2_550);
        expectCapturesWithoutPayments(100_000, 2_550);

        expectTrialBalance("""
                {
                  "currency": "THB",
                  "accounts": [
                    {"code": "1100", "name": "Provider receivable", "type": "ASSET",
                     "debitMinor": 102550, "creditMinor": 0, "balanceMinor": 102550},
                    {"code": "2100", "name": "Order funds held pending fulfilment", "type": "LIABILITY",
                     "debitMinor": 0, "creditMinor": 102550, "balanceMinor": 102550},
                    {"code": "2900", "name": "Unmatched receipts", "type": "LIABILITY",
                     "debitMinor": 0, "creditMinor": 0, "balanceMinor": 0}
                  ],
                  "totalDebitMinor": 102550,
                  "totalCreditMinor": 102550
                }""");
    }

    @Test
    void the_trial_balance_is_refused_without_credentials() {
        http.get().uri("/api/v1/ledger/trial-balance").exchange().expectStatus().isUnauthorized();
    }

    private void post(long satang) {
        transaction.executeWithoutResult(status -> ledger.postPaymentCapture(
                new PaymentCapture(UUID.randomUUID(), Money.thb(satang), Instant.now(), UUID.randomUUID())));
    }

    private void expectTrialBalance(String json) {
        http.get()
                .uri("/api/v1/ledger/trial-balance")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isOk()
                .expectHeader()
                .contentType(APPLICATION_JSON)
                .expectBody()
                .json(json, JsonCompareMode.STRICT);
    }
}
