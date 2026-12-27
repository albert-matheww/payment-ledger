package io.paymentledger.refund;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.paymentledger.gateway.GatewayEvent;
import io.paymentledger.ledger.Ledger;
import io.paymentledger.ledger.Ledger.Line;
import io.paymentledger.payment.PaymentProcessor.Outcome;

/** Records that the gateway finished, or rejected, a refund. */
@Component
public class RefundProcessor {
    private record Open(UUID id, long amount, long feeShare, String status, String merchant) {
    }

    private final JdbcClient jdbc;
    private final Ledger ledger;

    RefundProcessor(JdbcClient jdbc, Ledger ledger) {
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome apply(GatewayEvent event) {
        if (event.refundId() == null) {
            return Outcome.NEEDS_REVIEW; // a refund we never asked for
        }
        Optional<Open> found = jdbc.sql("""
                SELECT r.id, r.amount, r.fee_share, r.status, p.merchant
                  FROM refunds r JOIN payments p ON p.id = r.payment_id
                 WHERE r.id = :id
                   FOR UPDATE OF r""")
                .param("id", event.refundId())
                .query((rs, n) -> new Open(rs.getObject("id", UUID.class), rs.getLong("amount"),
                        rs.getLong("fee_share"), rs.getString("status"), rs.getString("merchant")))
                .optional();
        if (found.isEmpty()) {
            return Outcome.NEEDS_REVIEW;
        }
        Open refund = found.get();
        boolean processed = event.type() == GatewayEvent.Type.REFUND_PROCESSED;
        String status = processed ? "PROCESSED" : "FAILED";
        if (!refund.status().equals("PENDING")) {
            return refund.status().equals(status) ? Outcome.DUPLICATE : Outcome.NEEDS_REVIEW;
        }
        if (event.amount() != refund.amount()) {
            return Outcome.NEEDS_REVIEW;
        }

        String key = "refund:" + refund.id() + (processed ? ":processed" : ":failed");
        if (processed) {
            ledger.post(key, "refund.processed", "Refund " + refund.id(),
                    new Line("refunds:pending", refund.amount()),
                    new Line("gateway:clearing", -refund.amount()));
        } else {
            // Undo the reservation: the merchant and the fee get their shares back.
            ledger.post(key, "refund.failed", "Refund " + refund.id(),
                    new Line("refunds:pending", refund.amount()),
                    new Line(Ledger.merchant(refund.merchant()), -(refund.amount() - refund.feeShare())),
                    new Line("income:fees", -refund.feeShare()));
        }
        jdbc.sql("UPDATE refunds SET status = :status, updated_at = now() WHERE id = :id")
                .param("status", status).param("id", refund.id()).update();
        jdbc.sql("DELETE FROM refund_checks WHERE refund_id = :id").param("id", refund.id()).update();
        return Outcome.APPLIED;
    }
}
