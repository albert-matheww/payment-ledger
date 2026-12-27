package io.paymentledger.webhook;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.paymentledger.common.Tx;
import io.paymentledger.gateway.Gateways;
import io.paymentledger.payment.PaymentProcessor;
import io.paymentledger.refund.RefundProcessor;

/**
 * Works through stored webhooks. One transaction locks the event, applies it
 * and marks it done. If the server dies part way, all of it is undone and the
 * event is picked up again. SKIP LOCKED lets several workers run at once.
 */
@Component
public class InboxWorker {
    private static final Logger log = LoggerFactory.getLogger(InboxWorker.class);

    private record Stored(long id, UUID tenant, String gateway, String body) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final Gateways gateways;
    private final PaymentProcessor processor;

    private final RefundProcessor refunds;

    InboxWorker(Tx tx, JdbcClient jdbc, Gateways gateways, PaymentProcessor processor, RefundProcessor refunds) {
        this.refunds = refunds;
        this.tx = tx;
        this.jdbc = jdbc;
        this.gateways = gateways;
        this.processor = processor;
    }

    public int drain() {
        int handled = 0;
        while (processNext()) {
            handled++;
        }
        return handled;
    }

    private boolean processNext() {
        long[] claimed = {0};
        try {
            return tx.run(() -> {
                Optional<Stored> next = jdbc.sql("""
                        SELECT id, tenant_id, gateway, body FROM webhook_inbox
                         WHERE processed_at IS NULL AND next_attempt_at <= now()
                         ORDER BY id
                         LIMIT 1
                           FOR UPDATE SKIP LOCKED""")
                        .query((rs, n) -> new Stored(rs.getLong("id"), rs.getObject("tenant_id", UUID.class),
                                rs.getString("gateway"), rs.getString("body")))
                        .optional();
                if (next.isEmpty()) {
                    return false;
                }
                Stored event = next.get();
                claimed[0] = event.id();
                tx.select(event.tenant());

                PaymentProcessor.Outcome outcome = gateways.get(event.gateway()).parse(event.body())
                        .map(parsed -> parsed.isRefund()
                                ? refunds.apply(parsed)
                                : processor.apply(event.gateway(), parsed))
                        .orElse(PaymentProcessor.Outcome.IGNORED);

                jdbc.sql("""
                        UPDATE webhook_inbox
                           SET processed_at = now(), outcome = :outcome, attempts = attempts + 1
                         WHERE id = :id""")
                        .param("outcome", outcome.name()).param("id", event.id())
                        .update();
                return true;
            });
        } catch (RuntimeException error) {
            if (claimed[0] == 0) {
                throw error;
            }
            log.warn("Webhook {} failed and will be retried", claimed[0], error);
            // The work was rolled back, so record the failure separately.
            tx.run(() -> jdbc.sql("""
                    UPDATE webhook_inbox
                       SET attempts = attempts + 1, last_error = :error,
                           next_attempt_at = now() + make_interval(secs => least(300, power(2, attempts + 1)))
                     WHERE id = :id""")
                    .param("error", String.valueOf(error.getMessage())).param("id", claimed[0])
                    .update());
            return true;
        }
    }
}
