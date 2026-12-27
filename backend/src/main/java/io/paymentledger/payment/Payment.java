package io.paymentledger.payment;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

public record Payment(
        UUID id,
        String merchant,
        long amount,
        long fee,
        String status,
        String failureReason,
        String gateway,
        String orderRef,
        String gatewayPaymentId,
        OffsetDateTime expiresAt,
        OffsetDateTime createdAt,
        long refunded) {

    static Payment map(ResultSet rs, int row) throws SQLException {
        return new Payment(
                rs.getObject("id", UUID.class),
                rs.getString("merchant"),
                rs.getLong("amount"),
                rs.getLong("fee"),
                rs.getString("status"),
                rs.getString("failure_reason"),
                rs.getString("gateway"),
                rs.getString("gateway_ref"),
                rs.getString("gateway_payment_id"),
                rs.getObject("expires_at", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getLong("refunded"));
    }
}
