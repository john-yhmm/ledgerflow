package io.ledgerflow.payments;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** The body of a request that changes something by hand. The reason is stored in the audit log. */
record OperatorReason(
        @NotBlank @Pattern(regexp = "\\P{Cntrl}{1,500}", message = "must be one line of at most 500 characters")
        String reason) {}
