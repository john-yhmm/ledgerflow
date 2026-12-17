package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;

class ApplicationSecurityIT extends DatabaseTest {

    @Test
    void health_is_public_and_shows_no_details() {
        http.get()
                .uri("/actuator/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.status")
                .isEqualTo("UP")
                .jsonPath("$.components")
                .doesNotExist();
    }

    @Test
    void metrics_are_refused_without_credentials() {
        http.get().uri("/actuator/prometheus").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void metrics_are_refused_with_a_wrong_password() {
        http.get()
                .uri("/actuator/prometheus")
                .headers(headers -> headers.setBasicAuth("operator", "wrong"))
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    @Test
    void the_operator_can_read_metrics() {
        http.get()
                .uri("/actuator/prometheus")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .value(metrics -> assertThat(metrics).contains("hikaricp_connections"));
    }

    @Test
    void anything_not_listed_is_refused_even_for_the_operator() {
        http.get().uri("/actuator/env").exchange().expectStatus().isUnauthorized();
        http.get()
                .uri("/actuator/env")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    /** There is no TLS and no rate limit, so the application must not be reachable from other machines. */
    @Test
    void the_application_listens_on_this_machine_only(@Value("${server.address}") String address) {
        assertThat(address).isEqualTo("127.0.0.1");
    }

    @Test
    void no_session_is_created() {
        http.get()
                .uri("/actuator/prometheus")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectHeader()
                .doesNotExist("Set-Cookie");
    }
}
