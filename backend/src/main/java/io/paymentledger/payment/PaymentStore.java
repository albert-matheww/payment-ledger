package io.paymentledger.payment;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** SQL for the payments table. Every method needs a company already selected. */
@Component
public class PaymentStore {
    /**
     * A payment, with how much of it has been refunded or is on its way back.
     * That figure is for showing: a new refund adds it up again under the lock.
     */
    static final String SELECT = """
            SELECT p.*, (SELECT COALESCE(SUM(r.amount), 0) FROM refunds r
                          WHERE r.payment_id = p.id AND r.status <> 'FAILED') AS refunded
              FROM payments p""";

    private final JdbcClient jdbc;

    public PaymentStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Payment> find(UUID id) {
        return jdbc.sql(SELECT + " WHERE p.id = :id")
                .param("id", id)
                .query(Payment::map)
                .optional();
    }

    public Optional<Payment> lock(UUID id) {
        return jdbc.sql(SELECT + " WHERE p.id = :id FOR UPDATE OF p")
                .param("id", id)
                .query(Payment::map)
                .optional();
    }

    /** Locks the row, so two events about one payment are handled in turn. */
    Optional<Payment> lockByOrder(String gateway, String orderRef) {
        return jdbc.sql(SELECT + " WHERE p.gateway = :gateway AND p.gateway_ref = :ref FOR UPDATE OF p")
                .param("gateway", gateway)
                .param("ref", orderRef)
                .query(Payment::map)
                .optional();
    }

    void recordFailure(UUID id, String reason) {
        jdbc.sql("UPDATE payments SET failure_reason = :reason, updated_at = now() WHERE id = :id")
                .param("reason", reason).param("id", id).update();
    }

    void markSucceeded(UUID id, String gatewayPaymentId) {
        jdbc.sql("""
                UPDATE payments
                   SET status = 'SUCCEEDED', gateway_payment_id = :payment, failure_reason = NULL,
                       updated_at = now()
                 WHERE id = :id""")
                .param("payment", gatewayPaymentId).param("id", id).update();
        stopChecking(id);
    }

    /** Gives up on an unpaid order. A payment that already succeeded is left alone. */
    public void closeIfPending(UUID id) {
        jdbc.sql("""
                UPDATE payments
                   SET status = CASE WHEN failure_reason IS NULL THEN 'EXPIRED' ELSE 'FAILED' END,
                       updated_at = now()
                 WHERE id = :id AND status = 'PENDING'""")
                .param("id", id).update();
        stopChecking(id);
    }

    private void stopChecking(UUID id) {
        jdbc.sql("DELETE FROM payment_checks WHERE payment_id = :id").param("id", id).update();
    }
}
