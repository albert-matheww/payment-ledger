package io.paymentledger.refund;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;
import io.paymentledger.gateway.GatewayEvent;
import io.paymentledger.gateway.Gateways;
import io.paymentledger.gateway.PaymentGateway.GatewayRefund;
import io.paymentledger.gateway.PaymentGateway.RefundStatus;
import io.paymentledger.ledger.Ledger;
import io.paymentledger.ledger.Ledger.Line;
import io.paymentledger.payment.Payment;
import io.paymentledger.payment.PaymentStore;

@Service
public class RefundService {
    private static final Logger log = LoggerFactory.getLogger(RefundService.class);

    record Created(Refund refund, boolean replayed) {
    }

    private record Saved(UUID id, boolean replayed) {
    }

    private record Totals(long amount, long fee) {
    }

    private record ToSend(long amount, String status, String gateway, String paymentRef) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final PaymentStore payments;
    private final Ledger ledger;
    private final Gateways gateways;
    private final RefundProcessor processor;
    private final Duration firstCheckAfter;

    RefundService(Tx tx, JdbcClient jdbc, PaymentStore payments, Ledger ledger, Gateways gateways,
            RefundProcessor processor, @Value("${app.first-check-after}") Duration firstCheckAfter) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.payments = payments;
        this.ledger = ledger;
        this.gateways = gateways;
        this.processor = processor;
        this.firstCheckAfter = firstCheckAfter;
    }

    /** Reserves the money and commits, then asks the gateway to send it back. */
    Created create(UUID tenant, UUID paymentId, String key, long amount) {
        if (key.isBlank() || key.length() > 200) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "invalid_request", "Idempotency-Key must be 1-200 characters");
        }
        String hash = Crypto.sha256(paymentId + "|" + amount);
        Saved saved = tx.forTenant(tenant, () -> save(tenant, paymentId, key, hash, amount));
        send(tenant, saved.id());
        return new Created(get(tenant, saved.id()), saved.replayed());
    }

    private Saved save(UUID tenant, UUID paymentId, String key, String hash, long amount) {
        // Locking the payment makes refunds of it take turns.
        Payment payment = payments.lock(paymentId)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such payment"));

        Optional<Saved> existing = jdbc.sql("SELECT id, request_hash FROM refunds WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, n) -> {
                    if (!rs.getString("request_hash").equals(hash)) {
                        throw keyReused();
                    }
                    return new Saved(rs.getObject("id", UUID.class), true);
                })
                .optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        if (!payment.status().equals("SUCCEEDED")) {
            throw new ApiError(HttpStatus.valueOf(422), "not_refundable", "Only a successful payment can be refunded");
        }

        Totals refunded = jdbc.sql("""
                SELECT COALESCE(SUM(amount), 0) AS amount, COALESCE(SUM(fee_share), 0) AS fee
                  FROM refunds WHERE payment_id = :payment AND status <> 'FAILED'""")
                .param("payment", paymentId)
                .query((rs, n) -> new Totals(rs.getLong("amount"), rs.getLong("fee")))
                .single();
        long left = payment.amount() - refunded.amount();
        if (amount > left) {
            throw new ApiError(HttpStatus.valueOf(422), "exceeds_payment",
                    "Only " + rupees(left) + " of this payment is left to refund");
        }
        if (left > amount && left - amount < RefundController.SMALLEST) {
            throw new ApiError(HttpStatus.valueOf(422), "remainder_too_small",
                    "That would leave " + rupees(left - amount) + ", too little to refund later. Refund all "
                            + rupees(left) + " instead");
        }
        long total = refunded.amount() + amount;
        // The fee comes back in proportion, and exactly in full on a full refund.
        long feeShare = Math.min(amount,
                Math.max(0, payment.fee() * total / payment.amount() - refunded.fee()));

        UUID id = UUID.randomUUID();
        int inserted = jdbc.sql("""
                INSERT INTO refunds (id, tenant_id, payment_id, idempotency_key, request_hash, amount, fee_share)
                VALUES (:id, :tenant, :payment, :key, :hash, :amount, :fee)
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING""")
                .param("id", id).param("tenant", tenant).param("payment", paymentId).param("key", key)
                .param("hash", hash).param("amount", amount).param("fee", feeShare)
                .update();
        if (inserted == 0) {
            throw keyReused(); // taken just now by a refund of another payment
        }

        ledger.open("refunds:pending", "LIABILITY");
        ledger.post("refund:" + id + ":requested", "refund.requested", "Refund of payment " + paymentId,
                new Line(Ledger.merchant(payment.merchant()), amount - feeShare),
                new Line("income:fees", feeShare),
                new Line("refunds:pending", -amount));
        jdbc.sql("INSERT INTO refund_checks (refund_id, tenant_id, check_at) VALUES (:id, :tenant, :at)")
                .param("id", id).param("tenant", tenant)
                .param("at", OffsetDateTime.now().plus(firstCheckAfter))
                .update();
        return new Saved(id, false);
    }

    private static String rupees(long paise) {
        return String.format("₹%d.%02d", paise / 100, paise % 100);
    }

    private static ApiError keyReused() {
        return new ApiError(HttpStatus.CONFLICT, "idempotency_key_reused",
                "This key was already used for a different request");
    }

    /**
     * Sends a pending refund to the gateway. If we cannot tell whether it
     * arrived, it stays pending and the sweeper calls this again.
     */
    public void send(UUID tenant, UUID refundId) {
        ToSend refund = tx.forTenant(tenant, () -> jdbc.sql("""
                SELECT r.amount, r.status, p.gateway, p.gateway_payment_id
                  FROM refunds r JOIN payments p ON p.id = r.payment_id
                 WHERE r.id = :id""")
                .param("id", refundId)
                .query((rs, n) -> new ToSend(rs.getLong("amount"), rs.getString("status"), rs.getString("gateway"),
                        rs.getString("gateway_payment_id")))
                .single());
        if (!refund.status().equals("PENDING")) {
            return;
        }

        GatewayRefund sent;
        try {
            sent = gateways.get(refund.gateway()).refund(refund.paymentRef(), refundId, refund.amount());
        } catch (RestClientException error) {
            log.warn("Gateway did not answer about refund {}; will ask again", refundId, error);
            return;
        }

        tx.forTenant(tenant, () -> {
            jdbc.sql("UPDATE refunds SET gateway_ref = :ref, updated_at = now() WHERE id = :id")
                    .param("ref", sent.ref()).param("id", refundId).update();
            if (sent.status() != RefundStatus.PENDING) {
                GatewayEvent.Type type = sent.status() == RefundStatus.PROCESSED
                        ? GatewayEvent.Type.REFUND_PROCESSED
                        : GatewayEvent.Type.REFUND_FAILED;
                processor.apply(GatewayEvent.refund(type, refundId, refund.amount()));
            }
            return null;
        });
    }

    Refund get(UUID tenant, UUID id) {
        return tx.forTenant(tenant, () -> jdbc.sql("SELECT * FROM refunds WHERE id = :id")
                .param("id", id)
                .query(Refund::map)
                .optional()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such refund")));
    }

    List<Refund> recent(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql("SELECT * FROM refunds ORDER BY created_at DESC LIMIT 100")
                .query(Refund::map)
                .list());
    }
}
