package io.ledgerflow.payments;

import static io.ledgerflow.testing.SimpayWebhook.captured;

import io.ledgerflow.testing.DatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

/** The payment that an order registered is an ordinary payment for everything that happens to it afterwards. */
class PaymentOfAnOrderIT extends DatabaseTest {

    @Autowired
    InboxWorker worker;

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
