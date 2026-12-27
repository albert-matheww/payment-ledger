package io.paymentledger.gateway;

import java.util.UUID;

/**
 * A gateway's news, in our own terms. Payment events carry the order; refund
 * events carry our own refund id, which the gateway was given as a receipt.
 */
public record GatewayEvent(Type type, String orderRef, String paymentRef, long amount, String reason, UUID refundId) {
    public enum Type {
        CAPTURED, FAILED, REFUND_PROCESSED, REFUND_FAILED
    }

    public static GatewayEvent payment(Type type, String orderRef, String paymentRef, long amount, String reason) {
        return new GatewayEvent(type, orderRef, paymentRef, amount, reason, null);
    }

    public static GatewayEvent refund(Type type, UUID refundId, long amount) {
        return new GatewayEvent(type, null, null, amount, null, refundId);
    }

    public boolean isRefund() {
        return type == Type.REFUND_PROCESSED || type == Type.REFUND_FAILED;
    }
}
