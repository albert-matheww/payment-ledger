package io.paymentledger.refund;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
class RefundController {
    static final long SMALLEST = 100;

    /** In paise; at least ₹1. */
    record NewRefund(@NotNull @Min(value = SMALLEST, message = "must be at least ₹1 (100 paise)") Long amount) {
    }

    private final RefundService service;

    RefundController(RefundService service) {
        this.service = service;
    }

    @PostMapping("/payments/{paymentId}/refunds")
    ResponseEntity<Refund> create(
            @RequestAttribute("tenantId") UUID tenant,
            @PathVariable UUID paymentId,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody NewRefund body) {
        RefundService.Created created = service.create(tenant, paymentId, key, body.amount());
        return ResponseEntity.status(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(created.replayed()))
                .body(created.refund());
    }

    @GetMapping("/refunds")
    List<Refund> recent(@RequestAttribute("tenantId") UUID tenant) {
        return service.recent(tenant);
    }

    @GetMapping("/refunds/{id}")
    Refund get(@RequestAttribute("tenantId") UUID tenant, @PathVariable UUID id) {
        return service.get(tenant, id);
    }
}
