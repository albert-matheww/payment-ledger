package io.paymentledger.webhook;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;
import io.paymentledger.gateway.Receipts;

/**
 * The mock gateway's checkout page, as an API. The caller picks what goes
 * wrong. Its webhooks are signed and received like any other gateway's.
 */
@RestController
@ConditionalOnProperty(name = "app.mock-gateway", havingValue = "true", matchIfMissing = true)
class MockCheckoutController {
    enum Scenario {
        SUCCESS, DECLINE, LOST_WEBHOOK, DUPLICATE_WEBHOOK, OUT_OF_ORDER
    }

    record Pay(@NotNull Scenario scenario) {
    }

    private record Order(UUID tenant, long amount) {
    }

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final Tx tx;
    private final WebhookReceiver receiver;

    MockCheckoutController(JdbcClient jdbc, JsonMapper json, Tx tx, WebhookReceiver receiver) {
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
        this.receiver = receiver;
    }

    @PostMapping("/mock-gateway/orders/{ref}/pay")
    Map<String, Object> pay(@PathVariable String ref, @Valid @RequestBody Pay request) {
        Order order = jdbc.sql("SELECT tenant_id, amount FROM mock_orders WHERE ref = :ref")
                .param("ref", ref)
                .query((rs, n) -> new Order(rs.getObject("tenant_id", UUID.class), rs.getLong("amount")))
                .optional()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such order"));

        if (request.scenario() == Scenario.DECLINE) {
            deliver(order.tenant(), event("payment.failed", ref, null, order.amount(), "card_declined"));
            return Map.of("result", "declined");
        }

        jdbc.sql("UPDATE mock_orders SET status = 'PAID', payment_ref = :payment WHERE ref = :ref AND status = 'CREATED'")
                .param("payment", Crypto.token("pay_mock_")).param("ref", ref)
                .update();
        String paymentRef = jdbc.sql("SELECT payment_ref FROM mock_orders WHERE ref = :ref")
                .param("ref", ref).query(String.class).single();
        String captured = event("payment.captured", ref, paymentRef, order.amount(), null);

        switch (request.scenario()) {
            case SUCCESS -> deliver(order.tenant(), captured);
            case DUPLICATE_WEBHOOK -> {
                deliver(order.tenant(), captured);
                deliver(order.tenant(), captured);
                // The same news again under a new event id.
                deliver(order.tenant(), event("payment.captured", ref, paymentRef, order.amount(), null));
            }
            case OUT_OF_ORDER -> {
                deliver(order.tenant(), captured);
                deliver(order.tenant(), event("payment.failed", ref, null, order.amount(), "timeout"));
            }
            default -> {
                // LOST_WEBHOOK: the money moved but nobody told us.
            }
        }
        return Map.of("result", "paid", "paymentRef", paymentRef);
    }

    record ReportLine(String orderRef, String paymentRef, long amount) {
    }

    record ReportRefund(String refundRef, long amount) {
    }

    record Report(List<ReportLine> lines, List<ReportRefund> refunds) {
    }

    /** What the mock gateway would put in its next settlement report. */
    @GetMapping("/v1/mock-report")
    Report report(@RequestAttribute("tenantId") UUID tenant) {
        return tx.forTenant(tenant, () -> new Report(
                jdbc.sql("""
                        SELECT o.ref, o.payment_ref, o.amount
                          FROM mock_orders o LEFT JOIN payments p ON p.gateway_ref = o.ref
                         WHERE o.tenant_id = :tenant AND o.status = 'PAID' AND p.settled_report IS NULL
                         ORDER BY o.ref""")
                        .param("tenant", tenant)
                        .query((rs, n) -> new ReportLine(rs.getString("ref"), rs.getString("payment_ref"),
                                rs.getLong("amount")))
                        .list(),
                jdbc.sql("""
                        SELECT m.ref, m.amount
                          FROM mock_refunds m
                          JOIN mock_orders o ON o.payment_ref = m.payment_ref
                          LEFT JOIN refunds r ON r.gateway_ref = m.ref
                         WHERE o.tenant_id = :tenant AND m.status = 'PROCESSED' AND r.settled_report IS NULL
                         ORDER BY m.ref""")
                        .param("tenant", tenant)
                        .query((rs, n) -> new ReportRefund(rs.getString("ref"), rs.getLong("amount")))
                        .list()));
    }

    enum RefundScenario {
        SUCCESS, FAIL, LOST_WEBHOOK
    }

    record SettleRefund(@NotNull RefundScenario scenario) {
    }

    private record PendingRefund(UUID tenant, UUID refundId, long amount) {
    }

    /** The mock gateway finishing, or rejecting, a refund. */
    @PostMapping("/mock-gateway/refunds/{ref}/settle")
    Map<String, Object> settle(@PathVariable String ref, @Valid @RequestBody SettleRefund request) {
        PendingRefund refund = jdbc.sql("""
                SELECT o.tenant_id, r.refund_id, r.amount
                  FROM mock_refunds r JOIN mock_orders o ON o.payment_ref = r.payment_ref
                 WHERE r.ref = :ref""")
                .param("ref", ref)
                .query((rs, n) -> new PendingRefund(rs.getObject("tenant_id", UUID.class),
                        rs.getObject("refund_id", UUID.class), rs.getLong("amount")))
                .optional()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such refund"));

        boolean failed = request.scenario() == RefundScenario.FAIL;
        jdbc.sql("UPDATE mock_refunds SET status = :status WHERE ref = :ref AND status = 'PENDING'")
                .param("status", failed ? "FAILED" : "PROCESSED").param("ref", ref)
                .update();
        if (request.scenario() != RefundScenario.LOST_WEBHOOK) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("eventId", Crypto.token("evt_"));
            body.put("type", failed ? "refund.failed" : "refund.processed");
            body.put("amount", refund.amount());
            body.put("receipt", Receipts.of(refund.refundId()));
            deliver(refund.tenant(), json.writeValueAsString(body));
        }
        return Map.of("result", failed ? "failed" : "processed");
    }

    private String event(String type, String orderRef, String paymentRef, long amount, String reason) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("eventId", Crypto.token("evt_"));
        body.put("type", type);
        body.put("orderRef", orderRef);
        body.put("paymentRef", paymentRef);
        body.put("amount", amount);
        body.put("reason", reason);
        return json.writeValueAsString(body);
    }

    private void deliver(UUID tenant, String body) {
        String secret = tx.forTenant(tenant, () -> jdbc
                .sql("SELECT webhook_secret FROM tenant_settings WHERE tenant_id = :tenant")
                .param("tenant", tenant).query(String.class).single());
        String signature = Crypto.hmacSha256(body, secret);
        receiver.receive("mock", tenant, body, name -> name.equals("X-Signature") ? signature : null);
    }
}
