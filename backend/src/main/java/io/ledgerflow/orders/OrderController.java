package io.ledgerflow.orders;

import io.ledgerflow.orders.OrderCreation.Item;
import io.ledgerflow.orders.OrderCreation.NewOrder;
import io.ledgerflow.orders.Orders.Order;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/orders", produces = MediaType.APPLICATION_JSON_VALUE)
class OrderController {

    /** The same formats as a payment registered on its own. */
    private static final String REFERENCE = "[A-Za-z0-9_-]{1,64}";

    record ItemRequest(
            @NotNull UUID sellerId,

            @NotNull @Pattern(regexp = Text.ONE_LINE, message = Text.MESSAGE)
            String description,

            @NotNull @Positive Integer quantity,
            @NotNull @Positive Long unitPriceMinor) {}

    record OrderRequest(
            @NotNull @Pattern(regexp = REFERENCE) String orderReference,
            @NotNull @Pattern(regexp = "[a-z0-9-]{1,32}") String provider,
            @NotNull @Pattern(regexp = REFERENCE) String providerPaymentId,

            @NotNull @Pattern(regexp = "THB", message = "must be THB")
            String currency,

            @NotNull @Size(min = 1, max = 100) List<@NotNull @Valid ItemRequest> items) {}

    private final OrderCreation creation;
    private final Orders orders;

    OrderController(OrderCreation creation, Orders orders) {
        this.creation = creation;
        this.orders = orders;
    }

    @GetMapping("/{id}")
    Order find(@PathVariable UUID id) {
        return orders.find(id).orElseThrow(OrderProblem::notFound);
    }

    @GetMapping(params = "orderReference")
    Order findByReference(@RequestParam @Pattern(regexp = REFERENCE) String orderReference) {
        return orders.findByReference(orderReference).orElseThrow(OrderProblem::notFound);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Order> create(@Valid @RequestBody OrderRequest request, Principal operator) {
        var order = creation.create(
                new NewOrder(
                        request.orderReference(),
                        request.provider(),
                        request.providerPaymentId(),
                        request.items().stream()
                                .map(item -> new Item(
                                        item.sellerId(), item.description(), item.quantity(), item.unitPriceMinor()))
                                .toList()),
                operator.getName());
        return ResponseEntity.created(URI.create("/api/v1/orders/" + order.id()))
                .body(order);
    }
}
