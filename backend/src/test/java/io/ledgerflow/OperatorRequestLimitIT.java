package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;

import io.ledgerflow.testing.DatabaseTest;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;

/** A body is limited before it is parsed, so that one request cannot fill the heap. */
class OperatorRequestLimitIT extends DatabaseTest {

    private static final int LIMIT = 256 * 1024;

    @LocalServerPort
    int port;

    @Test
    void a_body_over_the_limit_is_refused_before_it_is_read() {
        post(padded(LIMIT + 1))
                .expectStatus()
                .isEqualTo(413)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("REQUEST_TOO_LARGE");

        assertThat(asSuperuser("SELECT 1 FROM orders.seller")).isEmpty();
    }

    @Test
    void a_body_up_to_the_limit_is_read() {
        post(padded(LIMIT)).expectStatus().isCreated();
    }

    /** Without a length the server cannot refuse it at once. Reading stops at the limit instead. */
    @Test
    void a_body_sent_in_chunks_stops_at_the_limit() throws Exception {
        var body = padded(LIMIT + 1).getBytes(StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/sellers"))
                .header("Content-Type", "application/json")
                .header(
                        "Authorization",
                        "Basic "
                                + Base64.getEncoder()
                                        .encodeToString(
                                                ("operator:" + OPERATOR_PASSWORD).getBytes(StandardCharsets.UTF_8)))
                .POST(BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
                .build();

        try (var client = HttpClient.newHttpClient()) {
            assertThat(client.send(request, BodyHandlers.discarding()).statusCode())
                    .isEqualTo(400);
        }
        assertThat(asSuperuser("SELECT 1 FROM orders.seller")).isEmpty();
    }

    /** Authentication comes first: a stranger learns nothing about limits. */
    @Test
    void without_credentials_the_size_does_not_matter() {
        http.post()
                .uri("/api/v1/sellers")
                .contentType(MediaType.APPLICATION_JSON)
                .body(padded(LIMIT + 1))
                .exchange()
                .expectStatus()
                .isUnauthorized();
    }

    private org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec post(String body) {
        return http.post()
                .uri("/api/v1/sellers")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    /** A valid registration of exactly this many bytes, filled up with spaces, which JSON allows. */
    private static String padded(int bytes) {
        var registration = "{\"name\": \"Alice\"}";
        return registration + " ".repeat(bytes - registration.length());
    }
}
