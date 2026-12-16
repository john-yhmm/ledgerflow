package io.ledgerflow.payments;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/** Refusals that a caller of the API can react to. The code is stable; the text is not. */
final class PaymentProblem extends ErrorResponseException {

    private PaymentProblem(HttpStatus status, String code, String detail, Throwable cause) {
        super(status, problem(status, code, detail), cause);
    }

    static PaymentProblem alreadyRegistered(Throwable cause) {
        return new PaymentProblem(
                HttpStatus.CONFLICT,
                "PAYMENT_ALREADY_REGISTERED",
                "A payment with this provider and provider payment id is already registered.",
                cause);
    }

    static PaymentProblem notFound() {
        return new PaymentProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "There is no such payment.", null);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
