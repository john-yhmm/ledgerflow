package io.ledgerflow.payments;

import io.ledgerflow.shared.ReasonText;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/** The body of a request that changes something by hand. The reason is stored in the audit log. */
record OperatorReason(
        @NotBlank @Pattern(regexp = ReasonText.FORMAT, message = ReasonText.MESSAGE)
        String reason) {}
