package io.paymentledger.recon;

import java.util.List;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/reconciliation")
class ReconciliationController {
    record Line(@NotBlank String orderRef, @NotBlank String paymentRef, @NotNull Long amount) {
    }

    record Refunded(@NotBlank String refundRef, @NotNull Long amount) {
    }

    record Report(
            @NotNull @Pattern(regexp = "[A-Za-z0-9._-]{1,100}") String reportId,
            @NotNull @Size(max = 5000) List<@NotNull @Valid Line> lines,
            @Size(max = 5000) List<@NotNull @Valid Refunded> refunds) {
    }

    private final ReconciliationService service;

    ReconciliationController(ReconciliationService service) {
        this.service = service;
    }

    @PostMapping
    ReconciliationService.Result reconcile(@RequestAttribute("tenantId") UUID tenant,
            @Valid @RequestBody Report report) {
        List<Refunded> refunds = report.refunds() == null ? List.of() : report.refunds();
        return service.reconcile(tenant, report.reportId(),
                report.lines().stream()
                        .map(line -> new ReconciliationService.ReportLine(
                                line.orderRef(), line.paymentRef(), line.amount()))
                        .toList(),
                refunds.stream()
                        .map(line -> new ReconciliationService.RefundLine(line.refundRef(), line.amount()))
                        .toList());
    }

    @GetMapping
    List<ReconciliationService.Result> recent(@RequestAttribute("tenantId") UUID tenant) {
        return service.recent(tenant);
    }
}
