package io.paymentledger.payment;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.gateway.GatewayEvent;

/**
 * Applies what a gateway says happened. Webhooks and the sweeper both come
 * through here, so there is one set of rules.
 */
@Component
public class PaymentProcessor {
    public enum Outcome {
        APPLIED, DUPLICATE, IGNORED, NEEDS_REVIEW
    }

    record Line(String account, long amount) {
    }

    private final PaymentStore payments;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    PaymentProcessor(PaymentStore payments, JdbcClient jdbc, JsonMapper json) {
        this.payments = payments;
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * MANDATORY: the status change and the ledger entry must be part of the
     * caller's transaction, so both happen or neither does.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Outcome apply(String gateway, GatewayEvent event) {
        Optional<Payment> found = payments.lockByOrder(gateway, event.orderRef());
        if (found.isEmpty()) {
            return Outcome.NEEDS_REVIEW;
        }
        Payment payment = found.get();
        return switch (event.type()) {
            case FAILED -> fail(payment, event);
            case CAPTURED -> capture(payment, event);
        };
    }

    /** A declined attempt leaves the order open, so the customer can retry. */
    private Outcome fail(Payment payment, GatewayEvent event) {
        if (!payment.status().equals("PENDING")) {
            return Outcome.IGNORED;
        }
        payments.recordFailure(payment.id(), event.reason());
        return Outcome.APPLIED;
    }

    private Outcome capture(Payment payment, GatewayEvent event) {
        if (payment.status().equals("SUCCEEDED")) {
            // A second, different charge on a paid order has to be refunded.
            return Objects.equals(payment.gatewayPaymentId(), event.paymentRef())
                    ? Outcome.DUPLICATE
                    : Outcome.NEEDS_REVIEW;
        }
        if (event.amount() != payment.amount()) {
            return Outcome.NEEDS_REVIEW;
        }

        List<Line> lines = new ArrayList<>();
        lines.add(new Line("gateway:clearing", payment.amount()));
        lines.add(new Line("merchant:" + payment.merchant(), -(payment.amount() - payment.fee())));
        if (payment.fee() > 0) {
            lines.add(new Line("income:fees", -payment.fee()));
        }
        jdbc.sql("SELECT entry_id FROM post_entry(:key, 'payment.captured', :description, CAST(:lines AS jsonb))")
                .param("key", "payment:" + payment.id())
                .param("description", "Payment " + payment.id())
                .param("lines", json.writeValueAsString(lines))
                .query(Long.class)
                .single();

        payments.markSucceeded(payment.id(), event.paymentRef());
        return Outcome.APPLIED;
    }
}
