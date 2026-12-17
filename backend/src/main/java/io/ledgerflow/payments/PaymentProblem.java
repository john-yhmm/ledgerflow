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

    static PaymentProblem notCaptured() {
        return new PaymentProblem(
                HttpStatus.CONFLICT, "PAYMENT_NOT_CAPTURED", "Only a captured payment has an entry.", null);
    }

    static PaymentProblem entryAlreadyCorrect() {
        return new PaymentProblem(
                HttpStatus.CONFLICT,
                "ENTRY_ALREADY_CORRECT",
                "Accounts, amount and time of the entry are already correct. This request posted nothing.",
                null);
    }

    static PaymentProblem eventNotFound() {
        return new PaymentProblem(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND", "There is no such event.", null);
    }

    static PaymentProblem eventNotQuarantined() {
        return new PaymentProblem(
                HttpStatus.CONFLICT, "EVENT_NOT_QUARANTINED", "This is only possible for a quarantined event.", null);
    }

    static PaymentProblem eventCannotBeAccepted() {
        return new PaymentProblem(
                HttpStatus.CONFLICT,
                "EVENT_CANNOT_BE_ACCEPTED",
                "Only a capture in THB whose amount differs from the registered one can be accepted.",
                null);
    }

    static PaymentProblem amountNotConfirmed() {
        return new PaymentProblem(
                HttpStatus.CONFLICT, "AMOUNT_NOT_CONFIRMED", "This is not the amount that the event reports.", null);
    }

    static PaymentProblem alreadyCaptured() {
        return new PaymentProblem(
                HttpStatus.CONFLICT,
                "PAYMENT_ALREADY_CAPTURED",
                "The payment has been captured with another report. This is other money.",
                null);
    }

    static PaymentProblem unknownProvider() {
        return new PaymentProblem(HttpStatus.BAD_REQUEST, "PROVIDER_UNKNOWN", "There is no such provider.", null);
    }

    static PaymentProblem webhookRejected() {
        return new PaymentProblem(HttpStatus.UNAUTHORIZED, "WEBHOOK_REJECTED", "The webhook was rejected.", null);
    }

    static PaymentProblem webhookTooLarge() {
        return new PaymentProblem(
                HttpStatus.CONTENT_TOO_LARGE, "WEBHOOK_TOO_LARGE", "A webhook may have at most 65536 bytes.", null);
    }

    static PaymentProblem temporarilyUnavailable() {
        return new PaymentProblem(
                HttpStatus.SERVICE_UNAVAILABLE, "TEMPORARILY_UNAVAILABLE", "Please send this again later.", null);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
