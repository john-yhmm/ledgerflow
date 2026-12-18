package io.ledgerflow.messaging;

import io.ledgerflow.audit.AuditLog;
import io.ledgerflow.audit.OperatorAction;
import io.ledgerflow.messaging.OutboxQueue.DeadEvent;
import io.ledgerflow.shared.ReasonText;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Where an operator sees what the merchant was never told, and decides to try again. */
@RestController
@RequestMapping("/api/v1/outbox-events")
class OutboxEventController {

    record RequeueRequest(
            @NotBlank @Pattern(regexp = ReasonText.FORMAT, message = ReasonText.MESSAGE)
            String reason) {}

    /** @param count all dead events. The list has at most 100 of them; use {@code offset} for the next ones. */
    record DeadEvents(long count, List<DeadEvent> events) {}

    private final OutboxQueue queue;
    private final AuditLog audit;

    OutboxEventController(OutboxQueue queue, AuditLog audit) {
        this.queue = queue;
        this.audit = audit;
    }

    @GetMapping(params = "status=DEAD", produces = MediaType.APPLICATION_JSON_VALUE)
    DeadEvents dead(@RequestParam(defaultValue = "0") @PositiveOrZero int offset) {
        return new DeadEvents(queue.countDead(), queue.dead(offset));
    }

    @PostMapping(path = "/{id}/requeue", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void requeue(@PathVariable UUID id, @Valid @RequestBody RequeueRequest request, Principal operator) {
        if (!queue.requeue(id)) {
            throw queue.exists(id)
                    ? problem(HttpStatus.CONFLICT, "EVENT_NOT_DEAD", "Only a dead event can be requeued.")
                    : problem(HttpStatus.NOT_FOUND, "EVENT_NOT_FOUND", "There is no such event.");
        }
        audit.record(operator.getName(), OperatorAction.OUTBOX_EVENT_REQUEUED, id, request.reason());
    }

    private static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return new ErrorResponseException(status, problem, null);
    }
}
