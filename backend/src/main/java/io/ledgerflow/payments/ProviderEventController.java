package io.ledgerflow.payments;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.shared.ReasonText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Where an operator sees the events that could not be applied, and decides what becomes of them. */
@RestController
@RequestMapping("/api/v1/provider-events")
class ProviderEventController {

    /** @param amountMinor the reported amount, repeated by the operator to confirm it */
    record AcceptanceRequest(
            @NotNull Long amountMinor,

            @NotBlank @Pattern(regexp = ReasonText.FORMAT, message = ReasonText.MESSAGE)
            String reason) {}

    /** @param amountMinor the reported amount, repeated to confirm it. Left out if the event reports none. */
    record ClosingRequest(
            Long amountMinor,

            @NotBlank @Pattern(regexp = ReasonText.FORMAT, message = ReasonText.MESSAGE)
            String reason) {}

    private final Quarantine quarantine;
    private final CaptureAcceptance acceptance;
    private final EventClosing closing;
    private final Inbox inbox;
    private final AuditLog audit;

    ProviderEventController(
            Quarantine quarantine, CaptureAcceptance acceptance, EventClosing closing, Inbox inbox, AuditLog audit) {
        this.quarantine = quarantine;
        this.acceptance = acceptance;
        this.closing = closing;
        this.inbox = inbox;
        this.audit = audit;
    }

    @GetMapping(params = "status=QUARANTINED", produces = MediaType.APPLICATION_JSON_VALUE)
    Quarantine.Overview quarantined(@RequestParam(defaultValue = "0") @PositiveOrZero int offset) {
        return quarantine.overview(offset);
    }

    @PostMapping(path = "/{id}/requeue", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void requeue(@PathVariable UUID id, @Valid @RequestBody OperatorReason request, Principal operator) {
        if (!inbox.requeue(id)) {
            throw inbox.exists(id) ? PaymentProblem.eventNotQuarantined() : PaymentProblem.eventNotFound();
        }
        audit.record(operator.getName(), OperatorAction.PROVIDER_EVENT_REQUEUED, id, request.reason());
    }

    @PostMapping(path = "/{id}/accept", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void accept(@PathVariable UUID id, @Valid @RequestBody AcceptanceRequest request, Principal operator) {
        acceptance.accept(id, request.amountMinor(), request.reason(), operator.getName());
    }

    @PostMapping(path = "/{id}/close", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void close(@PathVariable UUID id, @Valid @RequestBody ClosingRequest request, Principal operator) {
        closing.close(id, request.amountMinor(), request.reason(), operator.getName());
    }
}
