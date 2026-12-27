package io.paymentledger.webhook;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;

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
            deliver(order, event("payment.failed", ref, null, order.amount(), "card_declined"));
            return Map.of("result", "declined");
        }

        jdbc.sql("UPDATE mock_orders SET status = 'PAID', payment_ref = :payment WHERE ref = :ref AND status = 'CREATED'")
                .param("payment", Crypto.token("pay_mock_")).param("ref", ref)
                .update();
        String paymentRef = jdbc.sql("SELECT payment_ref FROM mock_orders WHERE ref = :ref")
                .param("ref", ref).query(String.class).single();
        String captured = event("payment.captured", ref, paymentRef, order.amount(), null);

        switch (request.scenario()) {
            case SUCCESS -> deliver(order, captured);
            case DUPLICATE_WEBHOOK -> {
                deliver(order, captured);
                deliver(order, captured);
                // The same news again under a new event id.
                deliver(order, event("payment.captured", ref, paymentRef, order.amount(), null));
            }
            case OUT_OF_ORDER -> {
                deliver(order, captured);
                deliver(order, event("payment.failed", ref, null, order.amount(), "timeout"));
            }
            default -> {
                // LOST_WEBHOOK: the money moved but nobody told us.
            }
        }
        return Map.of("result", "paid", "paymentRef", paymentRef);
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

    private void deliver(Order order, String body) {
        String secret = tx.forTenant(order.tenant(), () -> jdbc
                .sql("SELECT webhook_secret FROM tenant_settings WHERE tenant_id = :tenant")
                .param("tenant", order.tenant()).query(String.class).single());
        String signature = Crypto.hmacSha256(body, secret);
        receiver.receive("mock", order.tenant(), body, name -> name.equals("X-Signature") ? signature : null);
    }
}
