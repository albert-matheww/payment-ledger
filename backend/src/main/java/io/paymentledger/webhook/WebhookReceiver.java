package io.paymentledger.webhook;

import java.util.UUID;
import java.util.function.UnaryOperator;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Tx;
import io.paymentledger.gateway.Gateways;
import io.paymentledger.gateway.PaymentGateway;

/**
 * Verifies and stores a webhook, and does nothing else. Gateways expect an
 * answer within seconds, so the real work happens afterwards.
 */
@Component
class WebhookReceiver {
    private final Tx tx;
    private final JdbcClient jdbc;
    private final Gateways gateways;

    WebhookReceiver(Tx tx, JdbcClient jdbc, Gateways gateways) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.gateways = gateways;
    }

    /** Returns false when this event was already stored. */
    boolean receive(String gatewayName, UUID tenant, String body, UnaryOperator<String> header) {
        PaymentGateway gateway = gateways.get(gatewayName);
        return tx.forTenant(tenant, () -> {
            String secret = jdbc.sql("SELECT webhook_secret FROM tenant_settings WHERE tenant_id = :tenant")
                    .param("tenant", tenant)
                    .query(String.class)
                    .optional()
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such company"));
            if (!gateway.signatureMatches(body, header, secret)) {
                throw new ApiError(HttpStatus.UNAUTHORIZED, "bad_signature", "Signature does not match");
            }
            String eventId = eventId(gateway, body, header);
            return jdbc.sql("""
                    INSERT INTO webhook_inbox (tenant_id, gateway, event_id, body)
                    VALUES (:tenant, :gateway, :event, :body)
                    ON CONFLICT (tenant_id, gateway, event_id) DO NOTHING""")
                    .param("tenant", tenant).param("gateway", gatewayName)
                    .param("event", eventId).param("body", body)
                    .update() == 1;
        });
    }

    /** A signed event we cannot read is refused here, not stored to fail for ever. */
    private static String eventId(PaymentGateway gateway, String body, UnaryOperator<String> header) {
        String id = null;
        try {
            id = gateway.eventId(body, header);
        } catch (JacksonException notJson) {
            // Refused below, the same as an event with no id.
        }
        if (id == null || id.isBlank()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "unreadable_event",
                    "The event could not be read, or it has no id");
        }
        return id;
    }
}
