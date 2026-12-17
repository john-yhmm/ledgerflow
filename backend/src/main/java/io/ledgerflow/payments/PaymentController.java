package io.ledgerflow.payments;

import io.ledgerflow.shared.Money;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.net.URI;
import java.security.Principal;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/payments", produces = MediaType.APPLICATION_JSON_VALUE)
class PaymentController {

    private static final String REFERENCE = "[A-Za-z0-9_-]{1,64}";

    /** @param amountMinor in satang */
    record RegistrationRequest(
            @NotNull @Pattern(regexp = "[a-z0-9-]{1,32}") String provider,
            @NotNull @Pattern(regexp = REFERENCE) String providerPaymentId,
            @NotNull @Pattern(regexp = REFERENCE) String orderReference,
            @NotNull @Positive Long amountMinor,

            @NotNull @Pattern(regexp = "THB", message = "must be THB")
            String currency) {}

    /** @param capturedAmountMinor what really arrived; null until then. Differs from the registered amount at times. */
    record PaymentView(
            UUID id,
            String provider,
            String providerPaymentId,
            String orderReference,
            long amountMinor,
            String currency,
            PaymentStatus status,
            Long capturedAmountMinor,
            Instant createdAt) {

        static PaymentView of(Payment payment) {
            var amount = payment.expectedAmount();
            return new PaymentView(
                    payment.id(),
                    payment.provider(),
                    payment.providerPaymentId(),
                    payment.orderReference(),
                    amount.minorUnits(),
                    amount.currency().getCurrencyCode(),
                    payment.status(),
                    payment.status() == PaymentStatus.CAPTURED
                            ? payment.capturedAmount().minorUnits()
                            : null,
                    payment.createdAt());
        }
    }

    private final PaymentRegistration registration;
    private final CaptureCorrection correction;
    private final Payments payments;

    PaymentController(PaymentRegistration registration, CaptureCorrection correction, Payments payments) {
        this.registration = registration;
        this.correction = correction;
        this.payments = payments;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PaymentView> register(@Valid @RequestBody RegistrationRequest request, Principal operator) {
        var payment = registration.register(
                request.provider(),
                request.providerPaymentId(),
                request.orderReference(),
                Money.thb(request.amountMinor()),
                operator.getName());
        return ResponseEntity.created(URI.create("/api/v1/payments/" + payment.id()))
                .body(PaymentView.of(payment));
    }

    @GetMapping("/{id}")
    PaymentView find(@PathVariable UUID id) {
        return payments.findById(id).map(PaymentView::of).orElseThrow(PaymentProblem::notFound);
    }

    @PostMapping(path = "/{id}/capture-entry/correct", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void correctCaptureEntry(@PathVariable UUID id, @Valid @RequestBody OperatorReason request, Principal operator) {
        correction.correct(id, request.reason(), operator.getName());
    }
}
