package io.paymentledger.refund;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

public record Refund(UUID id, UUID paymentId, long amount, long feeShare, String status, String gatewayRef,
        OffsetDateTime createdAt) {

    static Refund map(ResultSet rs, int row) throws SQLException {
        return new Refund(
                rs.getObject("id", UUID.class),
                rs.getObject("payment_id", UUID.class),
                rs.getLong("amount"),
                rs.getLong("fee_share"),
                rs.getString("status"),
                rs.getString("gateway_ref"),
                rs.getObject("created_at", OffsetDateTime.class));
    }
}
