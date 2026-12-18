package io.ledgerflow.payments;

import static io.ledgerflow.testing.SimpayWebhook.captured;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.transaction.IllegalTransactionStateException;

/** The payment that an order registered is an ordinary payment for everything that happens to it afterwards. */
class PaymentOfAnOrderIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

    @Autowired
    ExpectedPayments payments;

    /** Without the caller's transaction there would be a payment without its order. */
    @Test
    void a_payment_is_expected_only_within_the_callers_transaction() {
        assertThatExceptionOfType(IllegalTransactionStateException.class)
                .isThrownBy(() -> payments.expect(
                        new ExpectedPayments.ExpectedPayment("simpay", "pay_1", "order-1", Money.thb(100_000)),
                        "operator"));

        assertThat(asSuperuser("SELECT 1 FROM payments.payment")).isEmpty();
    }

    @Test
    void the_payment_of_an_order_is_captured_by_its_webhook() {
        var seller = http.post()
                .uri("/api/v1/sellers")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\": \"Alice\"}")
                .exchange()
                .returnResult()
                .getResponseHeaders()
                .getLocation()
                .getPath()
                .substring("/api/v1/sellers/".length());
        http.post()
                .uri("/api/v1/orders")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body("""
                        {"orderReference": "order-1", "provider": "simpay", "providerPaymentId": "pay_1",
                         "currency": "THB",
                         "items": [{"sellerId": "%s", "description": "tea", "quantity": 4, "unitPriceMinor": 25000}]}""".formatted(seller))
                .exchange()
                .expectStatus()
                .isCreated();

        deliver("msg_1", captured("pay_1", 100_000));
        worker.processNext();

        expectCaptures(100_000);
    }
}
