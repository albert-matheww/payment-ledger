package io.paymentledger.payout;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;
import io.paymentledger.ledger.Ledger;
import io.paymentledger.ledger.Ledger.Line;

/** Pays a merchant what it is owed. */
@Service
class PayoutService {
    record Payout(UUID id, String merchant, long amount, String status, OffsetDateTime createdAt) {
        static Payout map(ResultSet rs, int row) throws SQLException {
            return new Payout(rs.getObject("id", UUID.class), rs.getString("merchant"), rs.getLong("amount"),
                    rs.getString("status"), rs.getObject("created_at", OffsetDateTime.class));
        }
    }

    record Created(Payout payout, boolean replayed) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final Ledger ledger;

    PayoutService(Tx tx, JdbcClient jdbc, Ledger ledger) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.ledger = ledger;
    }

    /** Pays out the merchant's whole balance, moving it to "in transit". */
    Created create(UUID tenant, String key, String merchant) {
        if (key.isBlank() || key.length() > 200) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "invalid_request", "Idempotency-Key must be 1-200 characters");
        }
        String hash = Crypto.sha256(merchant);
        return tx.forTenant(tenant, () -> {
            // Payouts of one company take turns, so two of them cannot both
            // count on the same settled money.
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:tenant, 0))")
                    .param("tenant", tenant.toString())
                    .query((rs, n) -> 1)
                    .single();

            Optional<Created> existing = byKey(key, hash);
            if (existing.isPresent()) {
                return existing.get();
            }
            long balance = balance(Ledger.merchant(merchant));
            if (balance <= 0) {
                throw new ApiError(HttpStatus.valueOf(422), "nothing_to_pay_out", "This merchant is owed nothing");
            }
            // Only money the gateway has already sent to the bank can go out.
            if (balance > balance("bank:escrow") - balance("payouts:in_transit")) {
                throw new ApiError(HttpStatus.valueOf(422), "not_settled_yet",
                        "Not enough settled money in the bank yet. Close a settlement report first");
            }
            UUID id = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO payouts (id, tenant_id, merchant, idempotency_key, request_hash, amount)
                    VALUES (:id, :tenant, :merchant, :key, :hash, :amount)""")
                    .param("id", id).param("tenant", tenant).param("merchant", merchant).param("key", key)
                    .param("hash", hash).param("amount", balance)
                    .update();
            // A refund may have taken some of this money since we read the
            // balance. The overdraft rule then rejects the entry and nothing is saved.
            ledger.open("payouts:in_transit", "LIABILITY");
            ledger.post("payout:" + id + ":created", "payout.created", "Payout to " + merchant,
                    new Line(Ledger.merchant(merchant), balance),
                    new Line("payouts:in_transit", -balance));
            return new Created(find(id), false);
        });
    }

    private long balance(String account) {
        return jdbc.sql("SELECT balance FROM account_statement WHERE code = :code")
                .param("code", account)
                .query(Long.class)
                .optional()
                .orElse(0L);
    }

    private Optional<Created> byKey(String key, String hash) {
        return jdbc.sql("SELECT * FROM payouts WHERE idempotency_key = :key")
                .param("key", key)
                .query((rs, n) -> {
                    if (!rs.getString("request_hash").equals(hash)) {
                        throw new ApiError(HttpStatus.CONFLICT, "idempotency_key_reused",
                                "This key was already used for a different request");
                    }
                    return new Created(Payout.map(rs, n), true);
                })
                .optional();
    }

    private Payout find(UUID id) {
        return jdbc.sql("SELECT * FROM payouts WHERE id = :id").param("id", id).query(Payout::map).single();
    }

    /** What the bank said. */
    Payout resolve(UUID tenant, UUID id, boolean processed) {
        String status = processed ? "PROCESSED" : "REJECTED";
        return tx.forTenant(tenant, () -> {
            Payout payout = jdbc.sql("SELECT * FROM payouts WHERE id = :id FOR UPDATE")
                    .param("id", id).query(Payout::map).optional()
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such payout"));
            if (!payout.status().equals("PROCESSING")) {
                if (payout.status().equals(status)) {
                    return payout;
                }
                throw new ApiError(HttpStatus.CONFLICT, "already_resolved", "This payout already finished");
            }
            if (processed) {
                ledger.open("bank:escrow", "ASSET");
                ledger.post("payout:" + id + ":processed", "payout.processed", "Payout " + id,
                        new Line("payouts:in_transit", payout.amount()),
                        new Line("bank:escrow", -payout.amount()));
            } else {
                ledger.post("payout:" + id + ":rejected", "payout.rejected", "Payout " + id,
                        new Line("payouts:in_transit", payout.amount()),
                        new Line(Ledger.merchant(payout.merchant()), -payout.amount()));
            }
            jdbc.sql("UPDATE payouts SET status = :status, updated_at = now() WHERE id = :id")
                    .param("status", status).param("id", id).update();
            return find(id);
        });
    }

    List<Payout> recent(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql("SELECT * FROM payouts ORDER BY created_at DESC LIMIT 100")
                .query(Payout::map)
                .list());
    }
}
