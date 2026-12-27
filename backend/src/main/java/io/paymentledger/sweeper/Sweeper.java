package io.paymentledger.sweeper;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import io.paymentledger.common.Tx;
import io.paymentledger.gateway.GatewayEvent;
import io.paymentledger.gateway.Gateways;
import io.paymentledger.payment.Payment;
import io.paymentledger.payment.PaymentProcessor;
import io.paymentledger.payment.PaymentStore;
import io.paymentledger.refund.RefundService;

/** Asks the gateway about payments we have heard nothing about. */
@Component
public class Sweeper {
    private static final Logger log = LoggerFactory.getLogger(Sweeper.class);

    private record Due(UUID id, UUID tenant) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final Gateways gateways;
    private final PaymentStore payments;
    private final PaymentProcessor processor;

    private final RefundService refunds;

    Sweeper(Tx tx, JdbcClient jdbc, Gateways gateways, PaymentStore payments, PaymentProcessor processor,
            RefundService refunds) {
        this.refunds = refunds;
        this.tx = tx;
        this.jdbc = jdbc;
        this.gateways = gateways;
        this.payments = payments;
        this.processor = processor;
    }

    /** Re-sends, or asks about, refunds that are still pending. */
    public int sweepRefunds(OffsetDateTime now) {
        int checked = 0;
        for (Optional<Due> due = claimRefund(now); due.isPresent(); due = claimRefund(now)) {
            try {
                refunds.send(due.get().tenant(), due.get().id());
            } catch (RuntimeException error) {
                log.warn("Could not check refund {}; will try again", due.get().id(), error);
            }
            checked++;
        }
        return checked;
    }

    private Optional<Due> claimRefund(OffsetDateTime now) {
        return tx.run(() -> jdbc.sql("""
                UPDATE refund_checks SET check_at = :later
                 WHERE refund_id = (SELECT refund_id FROM refund_checks
                                     WHERE check_at <= :now
                                     ORDER BY check_at
                                     LIMIT 1
                                       FOR UPDATE SKIP LOCKED)
                RETURNING refund_id AS id, tenant_id""")
                .param("later", now.plusMinutes(1)).param("now", now)
                .query((rs, n) -> new Due(rs.getObject("id", UUID.class), rs.getObject("tenant_id", UUID.class)))
                .optional());
    }

    /** The time is passed in so that tests can move it forward. */
    public int sweep(OffsetDateTime now) {
        int checked = 0;
        for (Optional<Due> due = claim(now); due.isPresent(); due = claim(now)) {
            try {
                check(due.get(), now);
            } catch (RuntimeException error) {
                log.warn("Could not check payment {}; will try again", due.get().id(), error);
            }
            checked++;
        }
        return checked;
    }

    /** Takes one due payment and pushes its next check back a minute. */
    private Optional<Due> claim(OffsetDateTime now) {
        return tx.run(() -> jdbc.sql("""
                UPDATE payment_checks SET check_at = :later
                 WHERE payment_id = (SELECT payment_id FROM payment_checks
                                      WHERE check_at <= :now
                                      ORDER BY check_at
                                      LIMIT 1
                                        FOR UPDATE SKIP LOCKED)
                RETURNING payment_id, tenant_id""")
                .param("later", now.plusMinutes(1)).param("now", now)
                .query((rs, n) -> new Due(rs.getObject("payment_id", UUID.class),
                        rs.getObject("tenant_id", UUID.class)))
                .optional());
    }

    private void check(Due due, OffsetDateTime now) {
        Payment payment = tx.forTenant(due.tenant(), () -> payments.find(due.id()).orElseThrow());

        // Outside any transaction: this is a call to another company.
        Optional<GatewayEvent> capture = payment.orderRef() == null
                ? Optional.empty()
                : gateways.get(payment.gateway()).fetchCapture(payment.orderRef());

        tx.forTenant(due.tenant(), () -> {
            capture.ifPresent(event -> processor.apply(payment.gateway(), event));
            if (!now.isBefore(payment.expiresAt())) {
                payments.closeIfPending(payment.id());
            }
            return null;
        });
    }
}
