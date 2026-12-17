package io.ledgerflow.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.TestDatabase;
import io.ledgerflow.testing.TestDatabase.Role;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

class CaptureHistoryIT extends DatabaseTest {

    private static final UUID PAYMENT = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @Test
    void the_history_shows_the_wrong_entry_its_reversal_and_the_new_entry() throws SQLException {
        try (var connection = TestDatabase.connect(Role.APP)) {
            connection.setAutoCommit(false);
            var journal = new JournalRows(connection);
            journal.reversal(100_000, PAYMENT, 1); // debit and credit swapped
            journal.capture(100_000, PAYMENT, 2);
            journal.capture(100_000, PAYMENT, 3);
            journal.capture(2_550);
            connection.commit();
        }
        expectCapturesWithoutPayments(100_000, 2_550);
        expectCorrections(1);

        var stored = asSuperuser("""
                SELECT id, posted_at, correlation_id FROM ledger.journal_entry
                WHERE revision = 1 AND source_id = '%s'""".formatted(PAYMENT)).getFirst();
        history(PAYMENT)
                .expectStatus()
                .isOk()
                .expectHeader()
                .contentType(APPLICATION_JSON)
                .expectBody()
                .json("""
                        {
                          "paymentId": "00000000-0000-0000-0000-000000000001",
                          "entries": [
                            {"revision": 1, "reversal": false, "currency": "THB", "totalMinor": 100000,
                             "effectiveAt": "2026-12-01T03:00:00Z", "accountingDate": "2026-12-01",
                             "lines": [{"accountCode": "1100", "side": "CREDIT", "amountMinor": 100000,
                                        "paymentId": "00000000-0000-0000-0000-000000000001"},
                                       {"accountCode": "2100", "side": "DEBIT", "amountMinor": 100000}]},
                            {"revision": 2, "reversal": true, "currency": "THB", "totalMinor": 100000,
                             "lines": [{"accountCode": "1100", "side": "DEBIT", "amountMinor": 100000},
                                       {"accountCode": "2100", "side": "CREDIT", "amountMinor": 100000}]},
                            {"revision": 3, "reversal": false, "currency": "THB", "totalMinor": 100000,
                             "lines": [{"accountCode": "1100", "side": "DEBIT", "amountMinor": 100000},
                                       {"accountCode": "2100", "side": "CREDIT", "amountMinor": 100000}]}
                          ]
                        }""")
                // The comparison above ignores the order.
                .jsonPath("$.entries[*].revision")
                .isEqualTo(List.of(1, 2, 3))
                .jsonPath("$.entries[0].id")
                .isEqualTo(stored.get("id").toString())
                .jsonPath("$.entries[0].postedAt")
                .value(
                        String.class,
                        time -> assertThat(Instant.parse(time))
                                .isEqualTo(((Timestamp) stored.get("posted_at")).toInstant()))
                .jsonPath("$.entries[0].correlationId")
                .isEqualTo(stored.get("correlation_id").toString());
    }

    @Test
    void a_payment_without_an_entry_is_not_found() {
        history(PAYMENT)
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("ENTRY_NOT_FOUND");
    }

    @Test
    void the_history_is_refused_without_credentials() {
        http.get()
                .uri("/api/v1/ledger/payment-captures/{id}", PAYMENT)
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    private ResponseSpec history(UUID payment) {
        return http.get()
                .uri("/api/v1/ledger/payment-captures/{id}", payment)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange();
    }
}
