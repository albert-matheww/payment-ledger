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
        String ref = "order_mock_" + paymentId.toString().replace("-", "");
        jdbc.sql("INSERT INTO mock_orders (ref, tenant_id, amount) VALUES (:ref, :tenant, :amount) ON CONFLICT DO NOTHING")
                .param("ref", ref).param("tenant", tenant).param("amount", amount)
                .update();
        return ref;
    }

    @Override
    public Optional<GatewayEvent> fetchCapture(String orderRef) {
        return jdbc.sql("SELECT amount, payment_ref FROM mock_orders WHERE ref = :ref AND status = 'PAID'")
                .param("ref", orderRef)
                .query((rs, n) -> new GatewayEvent(GatewayEvent.Type.CAPTURED, orderRef,
                        rs.getString("payment_ref"), rs.getLong("amount"), null))
                .optional();
    }

    @Override
    public boolean signatureMatches(String body, UnaryOperator<String> header, String secret) {
        return Crypto.matches(header.apply("X-Signature"), Crypto.hmacSha256(body, secret));
    }

    @Override
    public String eventId(String body, UnaryOperator<String> header) {
        return json.readValue(body, MockEvent.class).eventId();
    }

    @Override
    public Optional<GatewayEvent> parse(String body) {
        MockEvent event = json.readValue(body, MockEvent.class);
        GatewayEvent.Type type = switch (event.type()) {
            case "payment.captured" -> GatewayEvent.Type.CAPTURED;
            case "payment.failed" -> GatewayEvent.Type.FAILED;
            default -> null;
        };
        return type == null
                ? Optional.empty()
                : Optional.of(new GatewayEvent(type, event.orderRef(), event.paymentRef(),
                        event.amount() == null ? 0 : event.amount(), event.reason()));
    }
}
