package io.paymentledger.payment;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;
import io.paymentledger.gateway.Gateways;

@Service
class PaymentService {
    record LedgerLine(String account, long amount) {
    }

    record PaymentView(Payment payment, List<LedgerLine> ledger) {
    }

    record AccountView(String code, String type, long balance) {
    }

    record Created(PaymentView view, boolean replayed) {
    }

    private record Saved(UUID id, boolean replayed) {
    }

    private record Settings(String gateway, int feeBps) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final PaymentStore payments;
    private final Gateways gateways;
    private final Duration ttl;
    private final Duration firstCheckAfter;

    PaymentService(Tx tx, JdbcClient jdbc, PaymentStore payments, Gateways gateways,
            @Value("${app.payment-ttl}") Duration ttl,
            @Value("${app.first-check-after}") Duration firstCheckAfter) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.payments = payments;
        this.gateways = gateways;
        this.ttl = ttl;
        this.firstCheckAfter = firstCheckAfter;
    }

    /**
     * Saves the payment and commits, and only then calls the gateway. A call to
     * another company cannot be rolled back, so it never sits inside a database
     * transaction. Repeating the request with the same key finishes the job.
     */
    Created create(UUID tenant, String key, String merchant, long amount) {
        if (key.isBlank() || key.length() > 200) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "invalid_request", "Idempotency-Key must be 1-200 characters");
        }
        String hash = Crypto.sha256(merchant + "|" + amount);
        Saved saved = tx.forTenant(tenant, () -> save(tenant, key, hash, merchant, amount));
        ensureGatewayOrder(tenant, saved.id());
        return new Created(get(tenant, saved.id()), saved.replayed());
    }

    private Saved save(UUID tenant, String key, String hash, String merchant, long amount) {
        Settings settings = jdbc.sql("SELECT gateway, fee_bps FROM tenant_settings WHERE tenant_id = :tenant")
                .param("tenant", tenant)
                .query((rs, n) -> new Settings(rs.getString("gateway"), rs.getInt("fee_bps")))
                .single();
        UUID id = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();

        // If another request holds the same key, this waits for it to finish.
        int inserted = jdbc.sql("""
                INSERT INTO payments (id, tenant_id, idempotency_key, request_hash, merchant,
                                      amount, fee, gateway, expires_at)
                VALUES (:id, :tenant, :key, :hash, :merchant, :amount, :fee, :gateway, :expires)
                ON CONFLICT (tenant_id, idempotency_key) DO NOTHING""")
                .param("id", id).param("tenant", tenant).param("key", key).param("hash", hash)
                .param("merchant", merchant).param("amount", amount)
                .param("fee", amount * settings.feeBps() / 10_000)
                .param("gateway", settings.gateway()).param("expires", now.plus(ttl))
                .update();

        if (inserted == 0) {
            return jdbc.sql("SELECT id, request_hash FROM payments WHERE tenant_id = :tenant AND idempotency_key = :key")
                    .param("tenant", tenant).param("key", key)
                    .query((rs, n) -> {
                        if (!rs.getString("request_hash").equals(hash)) {
                            throw new ApiError(HttpStatus.CONFLICT, "idempotency_key_reused",
                                    "This key was already used for a different request");
                        }
                        return new Saved(rs.getObject("id", UUID.class), true);
                    })
                    .single();
        }

        jdbc.sql("SELECT open_account(:code, 'LIABILITY')")
                .param("code", "merchant:" + merchant)
                .query(Long.class)
                .single();
        jdbc.sql("INSERT INTO payment_checks (payment_id, tenant_id, check_at) VALUES (:id, :tenant, :at)")
                .param("id", id).param("tenant", tenant).param("at", now.plus(firstCheckAfter))
                .update();
        return new Saved(id, false);
    }

    private void ensureGatewayOrder(UUID tenant, UUID id) {
        Payment payment = tx.forTenant(tenant, () -> payments.find(id).orElseThrow());
        if (payment.orderRef() != null || !payment.status().equals("PENDING")) {
            return;
        }
        String ref = gateways.get(payment.gateway()).createOrder(tenant, id, payment.amount());
        tx.forTenant(tenant, () -> jdbc
                .sql("UPDATE payments SET gateway_ref = :ref, updated_at = now() WHERE id = :id AND gateway_ref IS NULL")
                .param("ref", ref).param("id", id)
                .update());
    }

    PaymentView get(UUID tenant, UUID id) {
        return tx.forTenant(tenant, () -> {
            Payment payment = payments.find(id)
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such payment"));
            List<LedgerLine> lines = jdbc.sql("""
                    SELECT a.code, p.amount
                      FROM journal_entries e
                      JOIN postings p ON p.entry_id = e.id
                      JOIN accounts a ON a.id = p.account_id
                     WHERE e.idempotency_key = :key
                     ORDER BY p.id""")
                    .param("key", "payment:" + id)
                    .query((rs, n) -> new LedgerLine(rs.getString("code"), rs.getLong("amount")))
                    .list();
            return new PaymentView(payment, lines);
        });
    }

    List<AccountView> accounts(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql("SELECT code, type, balance FROM account_statement ORDER BY code")
                .query((rs, n) -> new AccountView(rs.getString("code"), rs.getString("type"), rs.getLong("balance")))
                .list());
    }
}
