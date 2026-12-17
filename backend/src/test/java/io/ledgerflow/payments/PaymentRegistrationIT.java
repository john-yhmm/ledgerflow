package io.ledgerflow.payments;

import static io.ledgerflow.testing.Rejection.CHECK_VIOLATION;
import static io.ledgerflow.testing.Rejection.NOT_NULL_VIOLATION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON;
import static org.springframework.http.MediaType.TEXT_PLAIN;

import io.ledgerflow.shared.Money;
import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.LockWaits;
import io.ledgerflow.testing.Rejection;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.client.RestTestClient.ResponseSpec;
import org.springframework.transaction.support.TransactionTemplate;

class PaymentRegistrationIT extends DatabaseTest {

    private static final String VALID = """
            {"provider": "simpay", "providerPaymentId": "pay_1", "orderReference": "order-1",
             "amountMinor": 100000, "currency": "THB"}""";

    @Autowired
    PaymentRegistration registration;

    @Autowired
    JdbcClient database;

    @Autowired
    TransactionTemplate transaction;

    @Test
    void a_payment_is_registered_and_can_be_read_back() {
        var location = post(VALID)
                .expectStatus()
                .isCreated()
                .expectBody()
                .json("""
                        {"provider": "simpay", "providerPaymentId": "pay_1", "orderReference": "order-1",
                         "amountMinor": 100000, "currency": "THB", "status": "PENDING"}""")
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
                .jsonPath("$.id")
                .isEqualTo(location.getPath().substring("/api/v1/payments/".length()))
                .jsonPath("$.providerPaymentId")
                .isEqualTo("pay_1")
                .jsonPath("$.createdAt")
                .isNotEmpty();
    }

    @Test
    void registration_is_audited_with_the_operator() {
        post(VALID).expectStatus().isCreated();

        assertThat(asSuperuser("SELECT operator, action, subject_id, reason FROM audit.operator_action"))
                .singleElement(InstanceOfAssertFactories.map(String.class, Object.class))
                .containsEntry("operator", "operator")
                .containsEntry("action", "PAYMENT_REGISTERED")
                .containsEntry(
                        "subject_id",
                        database.sql("SELECT id FROM payments.payment")
                                .query(UUID.class)
                                .single())
                .containsEntry("reason", null);
        // Written by the same transaction, so neither can exist without the other.
        assertThat(asSuperuser(
                        "SELECT xmin::text FROM payments.payment UNION SELECT xmin::text FROM audit.operator_action"))
                .hasSize(1);
    }

    @Test
    void without_an_audit_row_there_is_no_payment() {
        assertThat(Rejection.of(() -> registration.register("simpay", "pay_1", "order-1", Money.thb(100_000), null))
                        .sqlState())
                .isEqualTo(NOT_NULL_VIOLATION);

        assertThat(count("payments.payment")).isZero();
    }

    @Test
    void registering_the_same_provider_payment_again_changes_nothing() {
        post(VALID).expectStatus().isCreated();

        post(VALID.replace("100000", "999").replace("order-1", "order-2"))
                .expectStatus()
                .isEqualTo(HttpStatus.CONFLICT)
                .expectHeader()
                .contentType(APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("PAYMENT_ALREADY_REGISTERED");

        assertThat(database.sql("SELECT amount_minor FROM payments.payment")
                        .query(Long.class)
                        .list())
                .containsExactly(100_000L);
        assertThat(count("audit.operator_action")).isEqualTo(1);
    }

    @Test
    void another_broken_constraint_is_not_reported_as_a_duplicate() {
        var tooLong = "x".repeat(65);

        assertThat(Rejection.of(
                        () -> registration.register("simpay", "pay_1", tooLong, Money.thb(100_000), "operator")))
                .isEqualTo(new Rejection(CHECK_VIOLATION, "payment_order_reference_length"));
        assertThatThrownBy(() -> registration.register("simpay", "pay_1", tooLong, Money.thb(100_000), "operator"))
                .isNotInstanceOf(PaymentProblem.class);
    }

    @Test
    void the_same_payment_id_at_another_provider_is_another_payment() {
        post(VALID).expectStatus().isCreated();
        post(VALID.replace("simpay", "otherpay")).expectStatus().isCreated();
    }

    @Test
    void of_two_simultaneous_registrations_one_gets_a_conflict() throws Exception {
        var second = new CompletableFuture<ResponseSpec>();

        transaction.executeWithoutResult(status -> {
            registration.register("simpay", "pay_1", "order-1", Money.thb(100_000), "operator");
            second.completeAsync(() -> post(VALID));
            LockWaits.awaitOneBlockedSession();
        });

        second.join().expectStatus().isEqualTo(HttpStatus.CONFLICT);
        assertThat(count("payments.payment")).isEqualTo(1);
    }

    @Test
    void a_payment_at_an_unknown_provider_is_refused() {
        post(VALID.replace("simpay", "nobody"))
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("PROVIDER_UNKNOWN");
        assertThat(count("payments.payment")).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unacceptableBodies")
    void unclear_or_impossible_input_is_refused(String description, String body) {
        post(body)
                .expectStatus()
                .isBadRequest()
                .expectHeader()
                .contentType(APPLICATION_PROBLEM_JSON)
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("BAD_REQUEST");

        assertThat(count("payments.payment")).isZero();
        assertThat(count("audit.operator_action")).isZero();
    }

    static Stream<Arguments> unacceptableBodies() {
        return Stream.of(
                // Jackson would silently turn the first two into 100000.
                Arguments.of("decimal amount", VALID.replace("100000", "100000.99")),
                Arguments.of("amount as text", VALID.replace("100000", "\"100000\"")),
                Arguments.of("amount with exponent", VALID.replace("100000", "1e5")),
                Arguments.of("amount as true", VALID.replace("100000", "true")),
                Arguments.of("amount too large for 64 bits", VALID.replace("100000", "9223372036854775808")),
                Arguments.of("zero", VALID.replace("100000", "0")),
                Arguments.of("negative", VALID.replace("100000", "-100000")),
                Arguments.of("null amount", VALID.replace("100000", "null")),
                Arguments.of("no amount", VALID.replace("\"amountMinor\": 100000,", "")),
                Arguments.of("amount given twice", VALID.replace("100000", "100000, \"amountMinor\": 1")),
                Arguments.of("unknown field", VALID.replace("100000", "100000, \"amount\": 1000")),
                Arguments.of("other currency", VALID.replace("THB", "USD")),
                Arguments.of("lower-case currency", VALID.replace("THB", "thb")),
                Arguments.of("currency as number", VALID.replace("\"THB\"", "764")),
                Arguments.of("empty payment id", VALID.replace("pay_1", "")),
                Arguments.of("payment id with a space", VALID.replace("pay_1", "pay 1")),
                Arguments.of("payment id too long", VALID.replace("pay_1", "x".repeat(65))),
                Arguments.of("no provider", VALID.replace("\"provider\": \"simpay\",", "")),
                Arguments.of("text after the object", VALID + "{}"),
                Arguments.of("not JSON", "amount=100000"),
                Arguments.of("empty", ""));
    }

    @Test
    void a_validation_error_names_the_field_but_does_not_repeat_the_value() {
        var body = new String(post(VALID.replace("pay_1", "pay 1 <script>"))
                .expectBody()
                .jsonPath("$.errors[0].field")
                .isEqualTo("providerPaymentId")
                .returnResult()
                .getResponseBodyContent());

        assertThat(body).doesNotContain("script");
    }

    @Test
    void only_json_is_accepted() {
        http.post()
                .uri("/api/v1/payments")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(TEXT_PLAIN)
                .body(VALID)
                .exchange()
                .expectStatus()
                .isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE);
    }

    @Test
    void an_unknown_payment_is_not_found() {
        http.get()
                .uri("/api/v1/payments/" + UUID.randomUUID())
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isNotFound()
                .expectBody()
                .jsonPath("$.code")
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void an_id_in_the_wrong_format_is_refused_without_repeating_it() {
        var body = new String(http.get()
                .uri("/api/v1/payments/not-an-id")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .exchange()
                .expectStatus()
                .isBadRequest()
                .expectBody()
                .returnResult()
                .getResponseBodyContent());

        assertThat(body).contains("BAD_REQUEST").doesNotContain("not-an-id");
    }

    @Test
    void nothing_is_allowed_without_credentials() {
        http.post()
                .uri("/api/v1/payments")
                .contentType(APPLICATION_JSON)
                .body(VALID)
                .exchange()
                .expectStatus()
                .isUnauthorized();
        http.get()
                .uri("/api/v1/payments/" + UUID.randomUUID())
                .exchange()
                .expectStatus()
                .isUnauthorized();
        assertThat(count("payments.payment")).isZero();
    }

    private ResponseSpec post(String body) {
        return http.post()
                .uri("/api/v1/payments")
                .headers(headers -> headers.setBasicAuth("operator", OPERATOR_PASSWORD))
                .contentType(APPLICATION_JSON)
                .body(body)
                .exchange();
    }

    private long count(String table) {
        return (Long)
                asSuperuser("SELECT count(*) AS rows FROM " + table).getFirst().get("rows");
    }
}
