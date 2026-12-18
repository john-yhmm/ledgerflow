package io.ledgerflow.orders;

import io.ledgerflow.orders.Sellers.Seller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import java.security.Principal;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/sellers", produces = MediaType.APPLICATION_JSON_VALUE)
class SellerController {

    record RegistrationRequest(
            @NotNull @Pattern(regexp = Text.ONE_LINE, message = Text.MESSAGE)
            String name) {}

    private final Sellers sellers;

    SellerController(Sellers sellers) {
        this.sellers = sellers;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Seller> register(@Valid @RequestBody RegistrationRequest request, Principal operator) {
        var seller = sellers.register(request.name(), operator.getName());
        return ResponseEntity.created(URI.create("/api/v1/sellers/" + seller.id()))
                .body(seller);
    }

    @GetMapping("/{id}")
    Seller find(@PathVariable UUID id) {
        return sellers.find(id).orElseThrow(OrderProblem::sellerNotFound);
    }
}
