package io.paymentledger.payment;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import io.paymentledger.gateway.Gateways;
import io.paymentledger.ledger.Ledger;

@Service
class PaymentService {
    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    record LedgerLine(String account, long amount) {
    }

    record PaymentView(Payment payment, List<LedgerLine> ledger, String checkoutKey) {
    }

    record AccountView(String code, String type, long balance) {
    }

    record EntryView(long id, String kind, String description, OffsetDateTime at, List<LedgerLine> lines) {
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
    private final Ledger ledger;
    private final Gateways gateways;
    private final Duration ttl;
    private final Duration firstCheckAfter;

    PaymentService(Tx tx, JdbcClient jdbc, PaymentStore payments, Ledger ledger, Gateways gateways,
            @Value("${app.payment-ttl}") Duration ttl,
            @Value("${app.first-check-after}") Duration firstCheckAfter) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.payments = payments;
        this.ledger = ledger;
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

        ledger.openMerchant(merchant);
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
        String ref;
        try {
            ref = gateways.get(payment.gateway()).createOrder(tenant, id, payment.amount());
        } catch (RestClientException error) {
            log.warn("Gateway could not create an order for payment {}", id, error);
            throw new ApiError(HttpStatus.BAD_GATEWAY, "gateway_unavailable",
                    "The gateway did not respond. Retry with the same Idempotency-Key");
        }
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
            return new PaymentView(payment, lines, gateways.get(payment.gateway()).checkoutKey().orElse(null));
        });
    }

    /**
     * The browser says the customer paid. That is only a hint: after checking
     * the signature we ask the gateway, on the sweeper's next run.
     */
    void checkoutResult(UUID tenant, UUID id, String paymentRef, String signature) {
        Payment payment = tx.forTenant(tenant, () -> payments.find(id)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "not_found", "No such payment")));
        if (payment.orderRef() == null || !gateways.get(payment.gateway())
                .checkoutSignatureMatches(payment.orderRef(), paymentRef, signature)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "bad_signature", "Signature does not match");
        }
        tx.run(() -> jdbc.sql("UPDATE payment_checks SET check_at = now() WHERE payment_id = :id")
                .param("id", id)
                .update());
    }

    List<Payment> recent(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql(PaymentStore.SELECT + " ORDER BY p.created_at DESC LIMIT 100")
                .query(Payment::map)
                .list());
    }

    /** The ledger itself, newest entry first. */
    List<EntryView> entries(UUID tenant) {
        record Row(long id, String kind, String description, OffsetDateTime at, String account, long amount) {
        }
        List<Row> rows = tx.forTenant(tenant, () -> jdbc.sql("""
                SELECT e.id, e.kind, e.description, e.created_at, a.code, p.amount
                  FROM (SELECT * FROM journal_entries ORDER BY id DESC LIMIT 100) e
                  JOIN postings p ON p.entry_id = e.id
                  JOIN accounts a ON a.id = p.account_id
                 ORDER BY e.id DESC, p.id""")
                .query((rs, n) -> new Row(rs.getLong("id"), rs.getString("kind"), rs.getString("description"),
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("code"), rs.getLong("amount")))
                .list());
        Map<Long, EntryView> entries = new LinkedHashMap<>();
        for (Row row : rows) {
            entries.computeIfAbsent(row.id(),
                    id -> new EntryView(id, row.kind(), row.description(), row.at(), new ArrayList<>()))
                    .lines().add(new LedgerLine(row.account(), row.amount()));
        }
        return List.copyOf(entries.values());
    }

    List<AccountView> accounts(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql("SELECT code, type, balance FROM account_statement ORDER BY code")
                .query((rs, n) -> new AccountView(rs.getString("code"), rs.getString("type"), rs.getLong("balance")))
                .list());
    }
}
