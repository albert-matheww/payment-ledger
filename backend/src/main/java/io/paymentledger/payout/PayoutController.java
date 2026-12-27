package io.paymentledger.payout;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

import org.springframework.beans.factory.annotation.Value;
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

import io.paymentledger.common.ApiError;

@RestController
@RequestMapping("/v1/payouts")
class PayoutController {
    record NewPayout(@NotNull @Pattern(regexp = "[a-z0-9_-]{1,40}") String merchant) {
    }

    enum BankAnswer {
        PROCESSED, REJECTED
    }

    record Simulate(@NotNull BankAnswer result) {
    }

    private final PayoutService service;
    private final boolean mockBank;

    PayoutController(PayoutService service, @Value("${app.mock-gateway}") boolean mockBank) {
        this.service = service;
        this.mockBank = mockBank;
    }

    @PostMapping
    ResponseEntity<PayoutService.Payout> create(
            @RequestAttribute("tenantId") UUID tenant,
            @RequestHeader("Idempotency-Key") String key,
            @Valid @RequestBody NewPayout body) {
        PayoutService.Created created = service.create(tenant, key, body.merchant());
        return ResponseEntity.status(created.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .header("Idempotent-Replayed", String.valueOf(created.replayed()))
                .body(created.payout());
    }

    /** Test only: there is no real bank, so the caller plays its part. */
    @PostMapping("/{id}/simulate")
    PayoutService.Payout simulate(@RequestAttribute("tenantId") UUID tenant, @PathVariable UUID id,
            @Valid @RequestBody Simulate body) {
        if (!mockBank) {
            throw new ApiError(HttpStatus.NOT_FOUND, "not_found", "The mock bank is switched off");
        }
        return service.resolve(tenant, id, body.result() == BankAnswer.PROCESSED);
    }

    @GetMapping
    List<PayoutService.Payout> recent(@RequestAttribute("tenantId") UUID tenant) {
        return service.recent(tenant);
    }
}
