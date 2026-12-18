package io.ledgerflow.orders;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.ErrorResponseException;

/** Refusals that a caller of the API can react to. The code is stable; the text is not. */
final class OrderProblem extends ErrorResponseException {

    private OrderProblem(HttpStatus status, String code, String detail, Throwable cause) {
        super(status, problem(status, code, detail), cause);
    }

    static OrderProblem sellerNotFound() {
        return new OrderProblem(HttpStatus.NOT_FOUND, "SELLER_NOT_FOUND", "There is no such seller.", null);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
