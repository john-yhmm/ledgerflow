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

    static OrderProblem notFound() {
        return new OrderProblem(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "There is no such order.", null);
    }

    static OrderProblem sellerInOrderNotFound() {
        return new OrderProblem(
                HttpStatus.CONFLICT, "ORDER_SELLER_NOT_FOUND", "An item names a seller that does not exist.", null);
    }

    static OrderProblem alreadyExists() {
        return new OrderProblem(
                HttpStatus.CONFLICT, "ORDER_ALREADY_EXISTS", "An order with this reference exists already.", null);
    }

    static OrderProblem amountTooLarge() {
        return new OrderProblem(
                HttpStatus.BAD_REQUEST, "AMOUNT_TOO_LARGE", "An amount of this order is too large to be stored.", null);
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
