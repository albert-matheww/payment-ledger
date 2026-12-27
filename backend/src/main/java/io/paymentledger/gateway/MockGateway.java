package io.paymentledger.gateway;

import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.Crypto;

/** A stand-in gateway that can fail in ways a real test mode cannot. */
@Component
@ConditionalOnProperty(name = "app.mock-gateway", havingValue = "true", matchIfMissing = true)
class MockGateway implements PaymentGateway {
    private final JdbcClient jdbc;
    private final JsonMapper json;

    MockGateway(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public String name() {
        return "mock";
    }

    @Override
    public String createOrder(UUID tenant, UUID paymentId, long amount) {
        String ref = "order_mock_" + Receipts.of(paymentId);
        jdbc.sql("INSERT INTO mock_orders (ref, tenant_id, amount) VALUES (:ref, :tenant, :amount) ON CONFLICT DO NOTHING")
                .param("ref", ref).param("tenant", tenant).param("amount", amount)
                .update();
        return ref;
    }

    @Override
    public GatewayRefund refund(String paymentRef, UUID refundId, long amount) {
        String ref = "rfnd_mock_" + Receipts.of(refundId);
        jdbc.sql("""
                INSERT INTO mock_refunds (ref, refund_id, payment_ref, amount)
                VALUES (:ref, :id, :payment, :amount) ON CONFLICT DO NOTHING""")
                .param("ref", ref).param("id", refundId).param("payment", paymentRef).param("amount", amount)
                .update();
        String status = jdbc.sql("SELECT status FROM mock_refunds WHERE ref = :ref")
                .param("ref", ref).query(String.class).single();
        return new GatewayRefund(ref, RefundStatus.valueOf(status));
    }

    @Override
    public Optional<GatewayEvent> fetchCapture(String orderRef) {
        return jdbc.sql("SELECT amount, payment_ref FROM mock_orders WHERE ref = :ref AND status = 'PAID'")
                .param("ref", orderRef)
                .query((rs, n) -> GatewayEvent.payment(GatewayEvent.Type.CAPTURED, orderRef,
                        rs.getString("payment_ref"), rs.getLong("amount"), null))
                .optional();
    }

    @Override
    public boolean signatureMatches(String body, UnaryOperator<String> header, String secret) {
        return Crypto.matches(header.apply("X-Signature"), Crypto.hmacSha256(body, secret));
    }

    @Override
    public String eventId(String body, UnaryOperator<String> header) {
        MockEvent event = json.readValue(body, MockEvent.class);
        return event == null ? null : event.eventId();
    }

    @Override
    public Optional<GatewayEvent> parse(String body) {
        MockEvent event = json.readValue(body, MockEvent.class);
        GatewayEvent.Type type = switch (String.valueOf(event.type())) {
            case "payment.captured" -> GatewayEvent.Type.CAPTURED;
            case "payment.failed" -> GatewayEvent.Type.FAILED;
            case "refund.processed" -> GatewayEvent.Type.REFUND_PROCESSED;
            case "refund.failed" -> GatewayEvent.Type.REFUND_FAILED;
            default -> null;
        };
        if (type == null) {
            return Optional.empty();
        }
        long amount = event.amount() == null ? 0 : event.amount();
        return Optional.of(switch (type) {
            case CAPTURED, FAILED -> GatewayEvent.payment(type, event.orderRef(), event.paymentRef(),
                    amount, event.reason());
            case REFUND_PROCESSED, REFUND_FAILED -> GatewayEvent.refund(type, Receipts.read(event.receipt()), amount);
        });
    }
}
