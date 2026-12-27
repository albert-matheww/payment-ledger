package io.paymentledger.payment;

import java.util.Objects;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import io.paymentledger.gateway.GatewayEvent;
import io.paymentledger.ledger.Ledger;
import io.paymentledger.ledger.Ledger.Line;

/**
 * Applies what a gateway says happened. Webhooks and the sweeper both come
 * through here, so there is one set of rules.
 */
@Component
public class PaymentProcessor {
    public enum Outcome {
        APPLIED, DUPLICATE, IGNORED, NEEDS_REVIEW
    }

    private final PaymentStore payments;
    private final Ledger ledger;

    PaymentProcessor(PaymentStore payments, Ledger ledger) {
        this.payments = payments;
        this.ledger = ledger;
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
            case REFUND_PROCESSED, REFUND_FAILED -> throw new IllegalArgumentException("Not a payment event");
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

        ledger.post("payment:" + payment.id(), "payment.captured", "Payment " + payment.id(),
                new Line("gateway:clearing", payment.amount()),
                new Line(Ledger.merchant(payment.merchant()), -(payment.amount() - payment.fee())),
                new Line("income:fees", -payment.fee()));

        payments.markSucceeded(payment.id(), event.paymentRef());
        return Outcome.APPLIED;
    }
}
