package io.ledgerflow.payments;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** The body of a request that changes something by hand. The reason is stored in the audit log. */
record OperatorReason(
        @NotBlank @Pattern(regexp = OperatorReason.FORMAT, message = OperatorReason.MESSAGE)
        String reason) {

    static final String FORMAT = "\\P{Cntrl}{1,500}";
    static final String MESSAGE = "must be one line of at most 500 characters";
}
