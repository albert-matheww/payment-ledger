package io.paymentledger.payment;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1")
class PaymentController {
    /** The amount is in paise: ₹1 to ₹5,00,000. */
    record NewPayment(
            @NotNull @Pattern(regexp = "[a-z0-9_-]{1,40}",
                    message = "must be 1 to 40 small letters, digits, - or _") String merchant,
            @NotNull @Min(value = 100, message = "must be at least ₹1 (100 paise)")
            @Max(value = 50_000_000, message = "can be at most ₹5,00,000 (50000000 paise)") Long amount) {
    }

    private final PaymentService service;

    PaymentController(PaymentService service) {
        this.service = service;
    }

    @PostMapping("/payments")
    ResponseEntity<PaymentService.PaymentView> create(
            @RequestAttribute("tenantId") UUID tenant,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody NewPayment body) {
        PaymentService.Created created = service.create(tenant, key, body.merchant(), body.amount());
        return ResponseEntity.status(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(created.replayed()))
                .body(created.view());
    }

    @GetMapping("/payments/{id}")
    PaymentService.PaymentView get(@RequestAttribute("tenantId") UUID tenant, @PathVariable UUID id) {
        return service.get(tenant, id);
    }

    record CheckoutResult(@NotBlank String paymentRef, @NotBlank String signature) {
    }

    @PostMapping("/payments/{id}/checkout-result")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void checkoutResult(@RequestAttribute("tenantId") UUID tenant, @PathVariable UUID id,
            @Valid @RequestBody CheckoutResult body) {
        service.checkoutResult(tenant, id, body.paymentRef(), body.signature());
    }

    @GetMapping("/payments")
    List<Payment> recent(@RequestAttribute("tenantId") UUID tenant) {
        return service.recent(tenant);
    }

    @GetMapping("/entries")
    List<PaymentService.EntryView> entries(@RequestAttribute("tenantId") UUID tenant) {
        return service.entries(tenant);
    }

    @GetMapping("/accounts")
    List<PaymentService.AccountView> accounts(@RequestAttribute("tenantId") UUID tenant) {
        return service.accounts(tenant);
    }
}
