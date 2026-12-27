package io.paymentledger.gateway;

/** A gateway's news about an order, in our own terms. */
public record GatewayEvent(Type type, String orderRef, String paymentRef, long amount, String reason) {
    public enum Type {
        CAPTURED, FAILED
    }
}
