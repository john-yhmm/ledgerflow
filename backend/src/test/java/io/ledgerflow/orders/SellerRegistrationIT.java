package io.ledgerflow.orders;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;

class SellerRegistrationIT extends DatabaseTest {

    @Test
    void a_seller_is_registered_audited_and_can_be_read_back() {
        var location = register("{\"name\": \"ร้านชา Alice\"}")
                .expectStatus()
                .isCreated()
                .expectBody()
                .jsonPath("$.name")
                .isEqualTo("ร้านชา Alice")
                .returnResult()
                .getResponseHeaders()
                .getLocation();

        http.get()
                .uri(location)
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.name")
                .isEqualTo("ร้านชา Alice");
        assertThat(asSuperuser("""
                        SELECT a.operator || ' ' || (a.subject_id = s.id) || ' ' || (a.xmin = s.xmin) AS action
                        FROM audit.operator_action a CROSS JOIN orders.seller s
                        WHERE a.action = 'SELLER_REGISTERED'""")).extracting(row -> row.get("action")).containsExactly("operator true true");
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"name\": \"\"}",
                "{\"name\": \" \"}",
                "{\"name\": \"\\u200b\"}",
                "{\"name\": \"Alice\\u200b\"}",
                "{\"name\": \"two\\nlines\"}",
                "{\"name\": \"nul\\u0000\"}",
                "{\"name\": \"half\\ud800\"}",
                "{\"name\": \"Alice\", \"commissionBasisPoints\": 0}"
            })
    void a_name_that_cannot_be_read_is_refused(String body) {
        register(body).expectStatus().isBadRequest();

        assertThat(asSuperuser("SELECT 1 FROM orders.seller")).isEmpty();
    }

    /** Characters, not bytes or UTF-16 units: a letter outside the basic plane counts once, in Java and in PostgreSQL. */
    @ParameterizedTest
    @ValueSource(strings = {"a", "\uD835\uDC00"})
    void a_name_has_at_most_200_characters(String letter) {
        register("{\"name\": \"%s\"}".formatted(letter.repeat(201)))
                .expectStatus()
                .isBadRequest();
        register("{\"name\": \"%s\"}".formatted(letter.repeat(200)))
                .expectStatus()
                .isCreated();
    }

    @Test
    void an_unknown_seller_is_not_found() {
        http.get()
                .uri("/api/v1/sellers/{id}", UUID.randomUUID())
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("SELLER_NOT_FOUND");
    }

    @Test
    void sellers_are_refused_without_credentials() {
        http.post()
                .uri("/api/v1/sellers")
                .contentType(MediaType.APPLICATION_JSON)
                .body("{\"name\": \"Alice\"}")
                .exchange()
                .expectStatus()
                .isUnauthorized();
        http.get()
                .uri("/api/v1/sellers/{id}", UUID.randomUUID())
                .exchange()
                .expectStatus()
                .isUnauthorized();

        assertThat(asSuperuser("SELECT 1 FROM orders.seller")).isEmpty();
    }

    private ResponseSpec register(String body) {
        return http.post()
                .uri("/api/v1/sellers")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }
}
