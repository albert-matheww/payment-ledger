package io.paymentledger.gateway;

import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** Everything that differs between payment companies. */
public interface PaymentGateway {
    String name();

    /** Calling this twice for one payment must be harmless. */
    String createOrder(UUID tenant, UUID paymentId, long amount);

    enum RefundStatus {
        PENDING, PROCESSED, FAILED
    }

    record GatewayRefund(String ref, RefundStatus status) {
    }

    /**
     * Sends a refund, or returns the one already sent for this id. Safe to
     * repeat after a timeout, when we cannot know whether it arrived.
     */
    GatewayRefund refund(String paymentRef, UUID refundId, long amount);

    /** Asks whether the order has been paid, for when no webhook arrived. */
    Optional<GatewayEvent> fetchCapture(String orderRef);

    /** Checks the signature over the body exactly as it was received. */
    boolean signatureMatches(String body, UnaryOperator<String> header, String secret);

    String eventId(String body, UnaryOperator<String> header);

    /** Empty for kinds of event we take no action on. */
    Optional<GatewayEvent> parse(String body);

    /** The public key a browser checkout needs, if this gateway has one. */
    default Optional<String> checkoutKey() {
        return Optional.empty();
    }

    /** Checks what the browser reports back after checkout. */
    default boolean checkoutSignatureMatches(String orderRef, String paymentRef, String signature) {
        return false;
    }
}
