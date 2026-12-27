package io.paymentledger.recon;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import tools.jackson.databind.json.JsonMapper;

import io.paymentledger.common.ApiError;
import io.paymentledger.common.Crypto;
import io.paymentledger.common.Tx;
import io.paymentledger.ledger.Ledger;
import io.paymentledger.ledger.Ledger.Line;

/**
 * Compares a gateway's settlement report with our records. The money is only
 * booked to the bank when every line agrees.
 */
@Service
class ReconciliationService {
    record ReportLine(String orderRef, String paymentRef, long amount) {
    }

    record RefundLine(String refundRef, long amount) {
    }

    record Problem(String ref, String problem, long reported, Long recorded) {
    }

    record Result(String reportId, String status, int matched, long total, List<Problem> exceptions,
            List<String> awaitingSettlement) {
    }

    private record Ours(long amount, String status, String paymentRef, String settledReport) {
    }

    private record OurRefund(long amount, String status, String settledReport) {
    }

    private record Earlier(String requestHash, String status, String result) {
    }

    private final Tx tx;
    private final JdbcClient jdbc;
    private final Ledger ledger;
    private final JsonMapper json;

    ReconciliationService(Tx tx, JdbcClient jdbc, Ledger ledger, JsonMapper json) {
        this.tx = tx;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.json = json;
    }

    Result reconcile(UUID tenant, String reportId, List<ReportLine> lines, List<RefundLine> refunds) {
        String hash = Crypto.sha256(json.writeValueAsString(lines) + json.writeValueAsString(refunds));
        return tx.forTenant(tenant, () -> {
            // One reconciliation per company at a time, so nothing settles twice.
            jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:tenant, 0))")
                    .param("tenant", tenant.toString())
                    .query((rs, n) -> 1)
                    .single();

            Optional<Earlier> earlier = jdbc
                    .sql("SELECT request_hash, status, result::text FROM reconciliations WHERE report_id = :id")
                    .param("id", reportId)
                    .query((rs, n) -> new Earlier(rs.getString(1), rs.getString(2), rs.getString(3)))
                    .optional();
            if (earlier.isPresent() && earlier.get().status().equals("CLOSED")) {
                if (!earlier.get().requestHash().equals(hash)) {
                    throw new ApiError(HttpStatus.CONFLICT, "report_already_closed",
                            "A different report with this id was already closed");
                }
                return json.readValue(earlier.get().result(), Result.class);
            }

            Result result = compare(reportId, lines, refunds);
            if (result.status().equals("CLOSED")) {
                book(reportId, lines, refunds, result.total());
            }
            jdbc.sql("""
                    INSERT INTO reconciliations (tenant_id, report_id, request_hash, status, result)
                    VALUES (:tenant, :id, :hash, :status, CAST(:result AS jsonb))
                    ON CONFLICT (tenant_id, report_id)
                    DO UPDATE SET request_hash = excluded.request_hash, status = excluded.status,
                                  result = excluded.result""")
                    .param("tenant", tenant).param("id", reportId).param("hash", hash)
                    .param("status", result.status()).param("result", json.writeValueAsString(result))
                    .update();
            return result;
        });
    }

    /** The total is what reaches the bank: payments less refunds. */
    private Result compare(String reportId, List<ReportLine> lines, List<RefundLine> refunds) {
        List<Problem> problems = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long total = 0;
        int matched = 0;
        for (ReportLine line : lines) {
            Optional<Ours> found = jdbc.sql("""
                    SELECT amount, status, gateway_payment_id, settled_report FROM payments
                     WHERE gateway_ref = :ref""")
                    .param("ref", line.orderRef())
                    .query((rs, n) -> new Ours(rs.getLong("amount"), rs.getString("status"),
                            rs.getString("gateway_payment_id"), rs.getString("settled_report")))
                    .optional();
            String problem = problem(line, found, seen.add(line.orderRef()));
            if (problem == null) {
                matched++;
                total += line.amount();
            } else {
                problems.add(new Problem(line.orderRef(), problem, line.amount(),
                        found.map(Ours::amount).orElse(null)));
            }
        }

        for (RefundLine line : refunds) {
            Optional<OurRefund> found = jdbc.sql(
                    "SELECT amount, status, settled_report FROM refunds WHERE gateway_ref = :ref")
                    .param("ref", line.refundRef())
                    .query((rs, n) -> new OurRefund(rs.getLong("amount"), rs.getString("status"),
                            rs.getString("settled_report")))
                    .optional();
            String problem = problem(line, found, seen.add(line.refundRef()));
            if (problem == null) {
                matched++;
                total -= line.amount();
            } else {
                problems.add(new Problem(line.refundRef(), problem, line.amount(),
                        found.map(OurRefund::amount).orElse(null)));
            }
        }

        // Paid by our records but in no report yet. Not an error by itself.
        Set<String> awaiting = new LinkedHashSet<>(jdbc.sql("""
                SELECT gateway_ref FROM payments
                 WHERE status = 'SUCCEEDED' AND settled_report IS NULL
                 ORDER BY created_at""")
                .query(String.class)
                .list());
        awaiting.removeAll(seen);
        return new Result(reportId, problems.isEmpty() ? "CLOSED" : "BLOCKED", matched, total, problems,
                List.copyOf(awaiting));
    }

    private static String problem(ReportLine line, Optional<Ours> found, boolean firstTime) {
        if (!firstTime) {
            return "DUPLICATE_LINE";
        }
        if (found.isEmpty()) {
            return "UNKNOWN_ORDER";
        }
        Ours ours = found.get();
        if (!ours.status().equals("SUCCEEDED")) {
            return "NOT_RECORDED";
        }
        if (ours.amount() != line.amount()) {
            return "AMOUNT_MISMATCH";
        }
        if (!line.paymentRef().equals(ours.paymentRef())) {
            return "PAYMENT_REF_MISMATCH";
        }
        return ours.settledReport() == null ? null : "ALREADY_SETTLED";
    }

    private static String problem(RefundLine line, Optional<OurRefund> found, boolean firstTime) {
        if (!firstTime) {
            return "DUPLICATE_LINE";
        }
        if (found.isEmpty()) {
            return "UNKNOWN_REFUND";
        }
        OurRefund ours = found.get();
        if (!ours.status().equals("PROCESSED")) {
            return "NOT_RECORDED";
        }
        if (ours.amount() != line.amount()) {
            return "AMOUNT_MISMATCH";
        }
        return ours.settledReport() == null ? null : "ALREADY_SETTLED";
    }

    private void book(String reportId, List<ReportLine> lines, List<RefundLine> refunds, long total) {
        // The total is negative when refunds outweigh payments.
        if (total != 0) {
            ledger.open("bank:escrow", "ASSET");
            ledger.post("recon:" + reportId, "gateway.settled", "Settlement report " + reportId,
                    new Line("bank:escrow", total),
                    new Line("gateway:clearing", -total));
        }
        for (RefundLine line : refunds) {
            jdbc.sql("UPDATE refunds SET settled_report = :report WHERE gateway_ref = :ref")
                    .param("report", reportId).param("ref", line.refundRef())
                    .update();
        }
        for (ReportLine line : lines) {
            jdbc.sql("UPDATE payments SET settled_report = :report WHERE gateway_ref = :ref")
                    .param("report", reportId).param("ref", line.orderRef())
                    .update();
        }
    }

    List<Result> recent(UUID tenant) {
        return tx.forTenant(tenant, () -> jdbc
                .sql("SELECT result::text FROM reconciliations ORDER BY created_at DESC LIMIT 30")
                .query(String.class)
                .list()
                .stream()
                .map(text -> json.readValue(text, Result.class))
                .toList());
    }
}
